package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MqRuleCloneRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.MqMessage;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.MqService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class MqController {

    private final MqService mqService;
    private final ProjectGuard projectGuard;

    public MqController(MqService mqService, ProjectGuard projectGuard) {
        this.mqService = mqService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/mq/topics")
    public List<MqTopic> topics(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        return mqService.listTopics(projectId);
    }

    @PostMapping("/projects/{projectId}/mq/topics")
    @ResponseStatus(HttpStatus.CREATED)
    public MqTopic createTopic(@PathVariable Long projectId, @Valid @RequestBody MqTopicRequest request) {
        projectGuard.requireProjectEditor(projectId);
        return mqService.createTopic(projectId, request);
    }

    @DeleteMapping("/mq/topics/{topicId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteTopic(@PathVariable Long topicId) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        projectGuard.requireProjectEditor(topic.getProjectId());
        mqService.deleteTopic(topicId);
    }

    @GetMapping("/mq/topics/{topicId}/rules")
    public List<MqRule> rules(@PathVariable Long topicId,
                              @RequestParam(required = false) String environment) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(topic.getProjectId(), environment);
            return mqService.listRules(topicId, environment);
        }
        return projectGuard.filterByAccessibleEnvironment(topic.getProjectId(),
                mqService.listRules(topicId, null), MqRule::getEnvironmentId);
    }

    @PostMapping("/mq/topics/{topicId}/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public MqRule createRule(@PathVariable Long topicId, @Valid @RequestBody MqRuleRequest request) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        projectGuard.requireRequestedEnvironment(topic.getProjectId(), request.environmentId(), AccessLevel.EDIT);
        return mqService.createRule(topicId, request);
    }

    @PutMapping("/mq/rules/{ruleId}")
    public MqRule updateRule(@PathVariable Long ruleId, @Valid @RequestBody MqRuleRequest request) {
        projectGuard.requireMqRule(ruleId);
        return mqService.updateRule(ruleId, request);
    }

    @PostMapping("/mq/rules/{ruleId}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public MqRule cloneRule(@PathVariable Long ruleId,
                            @Valid @RequestBody(required = false) MqRuleCloneRequest request) {
        MqRule source = projectGuard.requireMqRule(ruleId);
        MqTopic topic = projectGuard.requireMqTopic(source.getTopicId());
        Long targetEnvironmentId = request == null ? null : request.environmentId();
        projectGuard.requireRequestedEnvironment(topic.getProjectId(),
                targetEnvironmentId == null ? source.getEnvironmentId() : targetEnvironmentId,
                AccessLevel.EDIT);
        return mqService.clone(ruleId, request == null ? new MqRuleCloneRequest(null, null, null) : request);
    }

    @DeleteMapping("/mq/rules/{ruleId}")
    public Map<String, Object> deleteRule(@PathVariable Long ruleId) {
        projectGuard.requireMqRule(ruleId);
        return Map.of("recycleItemId", mqService.deleteRule(ruleId));
    }

    @PostMapping("/mq/topics/{topicId}/publish")
    public PublishResponse publish(@PathVariable Long topicId,
                                   @RequestParam(required = false) String environment,
                                   @Valid @RequestBody PublishRequest request) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        projectGuard.requireEnvironmentByCodeForWrite(topic.getProjectId(), environment);
        return mqService.publish(topicId, request, environment);
    }

    /**
     * Messages carry no environment column, so consume/messages stay project-editor-only to avoid
     * exposing payloads that may have been produced against another user's personal environment.
     */
    @PostMapping("/mq/topics/{topicId}/consume")
    public List<MqMessage> consume(@PathVariable Long topicId) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        projectGuard.requireProjectEditor(topic.getProjectId());
        return mqService.consume(topicId);
    }

    @GetMapping("/mq/topics/{topicId}/messages")
    public List<MqMessage> messages(@PathVariable Long topicId,
                                    @RequestParam(defaultValue = "100") int limit) {
        MqTopic topic = projectGuard.requireMqTopic(topicId);
        projectGuard.requireProjectEditor(topic.getProjectId());
        return mqService.messages(topicId, limit);
    }
}
