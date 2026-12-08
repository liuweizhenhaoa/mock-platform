package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.MqMessage;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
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
        projectGuard.requireProject(projectId);
        return mqService.createTopic(projectId, request);
    }

    @DeleteMapping("/mq/topics/{topicId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteTopic(@PathVariable Long topicId) {
        projectGuard.requireMqTopic(topicId);
        mqService.deleteTopic(topicId);
    }

    @GetMapping("/mq/topics/{topicId}/rules")
    public List<MqRule> rules(@PathVariable Long topicId,
                              @RequestParam(required = false) String environment) {
        projectGuard.requireMqTopic(topicId);
        return mqService.listRules(topicId, environment);
    }

    @PostMapping("/mq/topics/{topicId}/rules")
    @ResponseStatus(HttpStatus.CREATED)
    public MqRule createRule(@PathVariable Long topicId, @Valid @RequestBody MqRuleRequest request) {
        projectGuard.requireMqTopic(topicId);
        return mqService.createRule(topicId, request);
    }

    @PutMapping("/mq/rules/{ruleId}")
    public MqRule updateRule(@PathVariable Long ruleId, @Valid @RequestBody MqRuleRequest request) {
        projectGuard.requireMqRule(ruleId);
        return mqService.updateRule(ruleId, request);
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
        projectGuard.requireMqTopic(topicId);
        return mqService.publish(topicId, request, environment);
    }

    @PostMapping("/mq/topics/{topicId}/consume")
    public List<MqMessage> consume(@PathVariable Long topicId) {
        projectGuard.requireMqTopic(topicId);
        return mqService.consume(topicId);
    }

    @GetMapping("/mq/topics/{topicId}/messages")
    public List<MqMessage> messages(@PathVariable Long topicId,
                                    @RequestParam(defaultValue = "100") int limit) {
        projectGuard.requireMqTopic(topicId);
        return mqService.messages(topicId, limit);
    }
}
