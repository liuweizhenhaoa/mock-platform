package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.MqRuleCloneRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MqMessage;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.MqMessageRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class MqService {

    public static final String RESOURCE_TYPE = "MQ_RULE";
    private static final long DEFAULT_TTL_SECONDS = 24L * 3600;

    private final MqTopicRepository topicRepository;
    private final MqRuleRepository ruleRepository;
    private final MqMessageRepository messageRepository;
    private final ProjectService projectService;
    private final LogService logService;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;
    private final RuleVersionService versionService;
    private final RecycleBinItemRepository recycleRepository;

    public MqService(MqTopicRepository topicRepository,
                     MqRuleRepository ruleRepository,
                     MqMessageRepository messageRepository,
                     ProjectService projectService,
                     LogService logService,
                     JsonSupport jsonSupport,
                     ActivityService activityService,
                     RuleVersionService versionService,
                     RecycleBinItemRepository recycleRepository) {
        this.topicRepository = topicRepository;
        this.ruleRepository = ruleRepository;
        this.messageRepository = messageRepository;
        this.projectService = projectService;
        this.logService = logService;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
        this.versionService = versionService;
        this.recycleRepository = recycleRepository;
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
    public List<MqRule> listRules(Long topicId, String environmentCode) {
        MqTopic topic = getTopic(topicId);
        if (environmentCode == null || environmentCode.isBlank()) {
            return ruleRepository.findByTopicIdOrderByIdAsc(topicId);
        }
        Long environmentId = projectService.resolveEnvironment(
                topic.getProjectId(), environmentCode).getId();
        return ruleRepository.findByTopicIdAndEnvironmentIdOrderByIdAsc(topicId, environmentId);
    }

    @Transactional
    public MqRule createRule(Long topicId, MqRuleRequest request) {
        return createRule(topicId, request, null);
    }

    @Transactional
    public MqRule createRule(Long topicId, MqRuleRequest request, String versionSummary) {
        return createRuleInternal(topicId, request, versionSummary, ActivityService.ACTION_CREATED);
    }

    /** Recreates a deleted rule from its recycle snapshot, recorded as RESTORED. */
    @Transactional
    public MqRule restoreRule(Long topicId, MqRuleRequest request, String versionSummary) {
        return createRuleInternal(topicId, request, versionSummary, ActivityService.ACTION_RESTORED);
    }

    private MqRule createRuleInternal(Long topicId, MqRuleRequest request, String versionSummary,
                                      String action) {
        MqTopic topic = getTopic(topicId);
        MqRule rule = new MqRule();
        rule.setTopicId(topicId);
        apply(rule, request, topic.getProjectId(), null);
        ruleRepository.save(rule);
        recordChange(rule, action, versionSummary, null);
        return rule;
    }

    @Transactional
    public MqRule updateRule(Long ruleId, MqRuleRequest request) {
        return updateRule(ruleId, request, null);
    }

    @Transactional
    public MqRule updateRule(Long ruleId, MqRuleRequest request, String versionSummary) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        MqTopic topic = getTopic(rule.getTopicId());
        apply(rule, request, topic.getProjectId(), rule.getEnvironmentId());
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_UPDATED, versionSummary, null);
        return rule;
    }

    /**
     * Copies an MQ rule into the same or another environment of the same project. The copy is
     * disabled by default, gets a 「（副本）」 name unless overridden, and never starts with an
     * already-expired deadline.
     */
    @Transactional
    public MqRule clone(Long ruleId, MqRuleCloneRequest request) {
        MqRule source = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        MqTopic topic = getTopic(source.getTopicId());
        Long environmentId = request.environmentId() == null
                ? source.getEnvironmentId()
                : projectService.requireProjectEnvironment(topic.getProjectId(), request.environmentId()).getId();
        Environment targetEnvironment = projectService.requireProjectEnvironment(topic.getProjectId(),
                environmentId);
        boolean enabled = request.enabled() != null && request.enabled();
        if (targetEnvironment.isProduction()) {
            enabled = false;
        }
        Instant now = Instant.now();
        Instant expiresAt = source.getExpiresAt();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            // An expired source must not produce an already-dead copy.
            expiresAt = now.plusSeconds(DEFAULT_TTL_SECONDS);
        }
        String name = request.name() == null || request.name().isBlank()
                ? copyName(source.getName())
                : truncate(request.name().trim(), 128);
        MqRuleRequest copy = new MqRuleRequest(name, source.getMatchType(), source.getMatchValue(),
                source.getReplyBody(), source.getDelayMs(), enabled, expiresAt, expiresAt == null,
                environmentId);
        return createRuleInternal(topic.getId(), copy,
                "复制 MQ 规则「" + source.getName() + "」", ActivityService.ACTION_CREATED);
    }

    @Transactional
    public MqRule setState(Long ruleId, boolean enabled, Instant expiresAt, String summary) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        if (enabled) {
            MqTopic topic = getTopic(rule.getTopicId());
            ProductionGuard.requireMockAllowed(projectService.requireProjectEnvironment(
                    topic.getProjectId(), rule.getEnvironmentId()));
        }
        boolean wasEnabled = rule.isEnabled();
        Instant previousExpiry = rule.getExpiresAt();
        rule.setEnabled(enabled);
        rule.setExpiresAt(expiresAt);
        ruleRepository.save(rule);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("previousEnabled", wasEnabled);
        extra.put("previousExpiresAt", previousExpiry == null ? null : previousExpiry.toString());
        recordChange(rule, enabled ? ActivityService.ACTION_ENABLED : ActivityService.ACTION_DISABLED,
                summary, extra);
        return rule;
    }

    @Transactional
    public MqRule expireRule(Long ruleId) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        rule.setEnabled(false);
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_EXPIRED, "到期自动停用", null);
        return rule;
    }

    @Transactional
    public Long deleteRule(Long ruleId) {
        MqRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        MqTopic topic = getTopic(rule.getTopicId());
        RecycleBinItem item = new RecycleBinItem();
        item.setProjectId(topic.getProjectId());
        item.setResourceType(RESOURCE_TYPE);
        item.setResourceId(rule.getId());
        item.setContainerId(topic.getId());
        item.setEnvironmentId(rule.getEnvironmentId());
        item.setResourceName(rule.getName());
        item.setSnapshot(versionService.snapshotJson(toRequest(rule)));
        item.setDeletedBy(AuditSupport.currentActor());
        recycleRepository.save(item);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("topicId", topic.getId());
        detail.put("topicName", topic.getName());
        detail.put("recycleItemId", item.getId());
        activityService.record(topic.getProjectId(), rule.getEnvironmentId(),
                ActivityService.ACTION_DELETED,
                RESOURCE_TYPE, rule.getId(), rule.getName(),
                "删除 MQ 规则「" + rule.getName() + "」（Topic " + topic.getName() + "）", detail);
        ruleRepository.delete(rule);
        return item.getId();
    }

    @Transactional
    public PublishResponse publish(Long topicId, PublishRequest request, String environmentCode) {
        MqTopic topic = getTopic(topicId);
        Environment environment = projectService.resolveEnvironment(topic.getProjectId(), environmentCode);
        ProductionGuard.requireMockAllowed(environment, "MQ Mock");
        long startedAt = System.nanoTime();

        MqMessage produced = new MqMessage();
        produced.setTopicId(topicId);
        produced.setDirection("PRODUCED");
        produced.setContent(request.content());
        produced.setHeaders(request.headers() == null || request.headers().isEmpty()
                ? null : jsonSupport.write(request.headers()));
        produced = messageRepository.save(produced);

        List<MqRule> enabledRules = ruleRepository
                .findByTopicIdAndEnabledTrueAndEnvironmentIdOrderByIdAsc(topicId, environment.getId());
        Instant now = Instant.now();
        List<MqMessage> replies = new ArrayList<>();
        MqRule matchedRule = null;
        for (MqRule rule : enabledRules) {
            if (rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now)) {
                continue;
            }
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
        logService.record(topic.getProjectId(), environment.getCode(), "MQ", "publish " + topic.getName(),
                matchedRule != null,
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

    private void apply(MqRule rule, MqRuleRequest request, Long projectId, Long existingEnvironmentId) {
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
        if (Boolean.TRUE.equals(request.permanent())) {
            rule.setExpiresAt(null);
        } else if (request.expiresAt() != null) {
            rule.setExpiresAt(request.expiresAt());
        }
        // Rules are always bound to exactly one environment. Omitting environmentId selects the
        // project default on create and keeps the current environment on update.
        Long environmentId;
        if (request.environmentId() != null) {
            environmentId = projectService.requireProjectEnvironment(
                    projectId, request.environmentId()).getId();
        } else if (existingEnvironmentId != null) {
            environmentId = existingEnvironmentId;
        } else {
            environmentId = projectService.ensureDefaultEnvironment(projectId).getId();
        }
        if (rule.getId() == null || rule.isEnabled()) {
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(projectId, environmentId));
        }
        rule.setEnvironmentId(environmentId);
    }

    private void recordChange(MqRule rule, String action, String versionSummary,
                              Map<String, Object> extra) {
        MqTopic topic = getTopic(rule.getTopicId());
        var version = versionService.record(topic.getProjectId(), rule.getEnvironmentId(),
                RESOURCE_TYPE, rule.getId(), toRequest(rule), versionSummary, null);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("topicId", topic.getId());
        detail.put("topicName", topic.getName());
        detail.put("environmentId", rule.getEnvironmentId());
        detail.put("enabled", rule.isEnabled());
        detail.put("expiresAt", rule.getExpiresAt());
        detail.put("version", version.getVersionNumber());
        detail.put("versionSummary", version.getSummary());
        if (extra != null) {
            detail.putAll(extra);
        }
        String verb = switch (action) {
            case ActivityService.ACTION_CREATED -> "创建";
            case ActivityService.ACTION_UPDATED -> "更新";
            case ActivityService.ACTION_ENABLED -> "启用";
            case ActivityService.ACTION_DISABLED -> "停用";
            case ActivityService.ACTION_EXPIRED -> "到期自动停用";
            case ActivityService.ACTION_RESTORED -> "恢复";
            default -> "变更";
        };
        activityService.record(topic.getProjectId(), rule.getEnvironmentId(), action,
                RESOURCE_TYPE, rule.getId(), rule.getName(),
                verb + " MQ 规则「" + rule.getName() + "」（Topic " + topic.getName() + "）",
                detail);
    }

    private MqRuleRequest toRequest(MqRule rule) {
        return new MqRuleRequest(rule.getName(), rule.getMatchType(), rule.getMatchValue(),
                rule.getReplyBody(), rule.getDelayMs(), rule.isEnabled(), rule.getExpiresAt(),
                rule.getExpiresAt() == null, rule.getEnvironmentId());
    }

    private String copyName(String sourceName) {
        String base = sourceName == null || sourceName.isBlank() ? "MQ 规则" : sourceName.trim();
        return truncate(base, 128 - 4) + "（副本）";
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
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
