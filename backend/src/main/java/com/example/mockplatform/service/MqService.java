package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.MqMessage;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.repository.MqMessageRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class MqService {

    private final MqTopicRepository topicRepository;
    private final MqRuleRepository ruleRepository;
    private final MqMessageRepository messageRepository;
    private final ProjectService projectService;
    private final LogService logService;
    private final JsonSupport jsonSupport;

    public MqService(MqTopicRepository topicRepository,
                     MqRuleRepository ruleRepository,
                     MqMessageRepository messageRepository,
                     ProjectService projectService,
                     LogService logService,
                     JsonSupport jsonSupport) {
        this.topicRepository = topicRepository;
        this.ruleRepository = ruleRepository;
        this.messageRepository = messageRepository;
        this.projectService = projectService;
        this.logService = logService;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public List<MqTopic> listTopics(Long projectId) {
        projectService.get(projectId);
        return topicRepository.findByProjectIdOrderByIdAsc(projectId);
    }

    @Transactional
    public MqTopic createTopic(Long projectId, MqTopicRequest request) {
        projectService.get(projectId);
        if (topicRepository.findByProjectIdAndName(projectId, request.name()).isPresent()) {
            throw new IllegalArgumentException("Topic '" + request.name() + "' already exists in project");
        }
        MqTopic topic = new MqTopic();
        topic.setProjectId(projectId);
        topic.setName(request.name());
        topic.setDescription(request.description());
        return topicRepository.save(topic);
    }

    @Transactional
    public void deleteTopic(Long topicId) {
        MqTopic topic = getTopic(topicId);
        ruleRepository.deleteByTopicId(topicId);
        messageRepository.deleteByTopicId(topicId);
        topicRepository.delete(topic);
    }

    @Transactional(readOnly = true)
    public List<MqRule> listRules(Long topicId) {
        getTopic(topicId);
        return ruleRepository.findByTopicIdOrderByIdAsc(topicId);
    }

    @Transactional
    public MqRule createRule(Long topicId, MqRuleRequest request) {
        getTopic(topicId);
        MqRule rule = new MqRule();
        rule.setTopicId(topicId);
        apply(rule, request);
        return ruleRepository.save(rule);
    }

    @Transactional
    public MqRule updateRule(Long ruleId, MqRuleRequest request) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        apply(rule, request);
        return ruleRepository.save(rule);
    }

    @Transactional
    public void deleteRule(Long ruleId) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        ruleRepository.delete(rule);
    }

    @Transactional
    public PublishResponse publish(Long topicId, PublishRequest request) {
        MqTopic topic = getTopic(topicId);
        long startedAt = System.nanoTime();

        MqMessage produced = new MqMessage();
        produced.setTopicId(topicId);
        produced.setDirection("PRODUCED");
        produced.setContent(request.content());
        produced.setHeaders(request.headers() == null || request.headers().isEmpty()
                ? null : jsonSupport.write(request.headers()));
        produced = messageRepository.save(produced);

        List<MqRule> enabledRules = ruleRepository.findByTopicIdAndEnabledTrueOrderByIdAsc(topicId);
        List<MqMessage> replies = new ArrayList<>();
        MqRule matchedRule = null;
        for (MqRule rule : enabledRules) {
            if (ruleMatches(rule, request.content())) {
                sleep(rule.getDelayMs());
                MqMessage reply = new MqMessage();
                reply.setTopicId(topicId);
                reply.setDirection("CONSUMED");
                reply.setContent(rule.getReplyBody());
                reply.setMatchedRuleId(rule.getId());
                reply.setConsumed(true);
                replies.add(messageRepository.save(reply));
                matchedRule = rule;
                break;
            }
        }

        String missReason = matchedRule != null ? null
                : enabledRules.isEmpty() ? "NO_RULE" : "NO_RULE_MATCH";
        String safeContent = LogSanitizer.text(request.content());
        String headers = request.headers() == null || request.headers().isEmpty()
                ? null : LogSanitizer.text(jsonSupport.write(request.headers()));
        long elapsedMs = elapsedMsCeil(startedAt);
        logService.record(topic.getProjectId(), "MQ", "publish " + topic.getName(), matchedRule != null,
                matchedRule == null ? null : matchedRule.getId(),
                matchedRule == null ? null : matchedRule.getName(),
                missReason,
                "content=" + safeContent, headers, safeContent,
                replies.isEmpty() ? "no auto reply" : replies.get(0).getContent(), elapsedMs);
        return new PublishResponse(produced, replies);
    }

    @Transactional
    public List<MqMessage> consume(Long topicId) {
        long startedAt = System.nanoTime();
        MqTopic topic = getTopic(topicId);
        List<MqMessage> pending = messageRepository.findByTopicIdAndConsumedFalseOrderByIdAsc(topicId);
        pending.forEach(m -> m.setConsumed(true));
        messageRepository.saveAll(pending);
        boolean matched = !pending.isEmpty();
        logService.record(topic.getProjectId(), "MQ", "consume " + topic.getName(), matched,
                null, null, matched ? null : "NO_MESSAGE",
                "pending=" + pending.size(), null, null,
                "consumed=" + pending.size(), elapsedMsCeil(startedAt));
        return pending;
    }

    @Transactional(readOnly = true)
    public List<MqMessage> messages(Long topicId, int limit) {
        getTopic(topicId);
        int bounded = Math.max(1, Math.min(limit, 200));
        List<MqMessage> all = messageRepository.findTop200ByTopicIdOrderByIdDesc(topicId);
        return all.size() <= bounded ? all : all.subList(0, bounded);
    }

    private MqTopic getTopic(Long topicId) {
        return topicRepository.findById(topicId)
                .orElseThrow(() -> new NotFoundException("MQ topic " + topicId + " not found"));
    }

    private void apply(MqRule rule, MqRuleRequest request) {
        String matchType = request.matchType().trim().toUpperCase();
        String matchValue = request.matchValue();
        if (!"ANY".equals(matchType)) {
            if (matchValue == null || matchValue.isBlank()) {
                throw new IllegalArgumentException("matchValue is required when matchType is " + matchType);
            }
            if ("REGEX".equals(matchType)) {
                try {
                    Pattern.compile(matchValue);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("Invalid regex in matchValue: " + e.getDescription());
                }
            }
        } else {
            matchValue = null;
        }
        rule.setName(request.name());
        rule.setMatchType(matchType);
        rule.setMatchValue(matchValue);
        rule.setReplyBody(request.replyBody());
        rule.setDelayMs(request.delayMs() == null ? 0 : request.delayMs());
        rule.setEnabled(request.enabled() == null || request.enabled());
    }

    private boolean ruleMatches(MqRule rule, String content) {
        return switch (rule.getMatchType()) {
            case "ANY" -> true;
            case "CONTAINS" -> content.contains(rule.getMatchValue());
            case "REGEX" -> Pattern.compile(rule.getMatchValue()).matcher(content).find();
            default -> false;
        };
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }

    private void sleep(int delayMs) {
        if (delayMs <= 0) {
            return;
        }
        try {
            Thread.sleep(Math.min(delayMs, 60000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
