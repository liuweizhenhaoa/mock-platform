package com.example.mockplatform.security;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.ProjectRepository;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

/**
 * Enforces that the current session user owns the project behind a requested resource.
 * Sub-resources are always resolved back to their project before the ownership check.
 */
@Component
public class ProjectGuard {

    private final ProjectRepository projectRepository;
    private final HttpMockRuleRepository httpMockRuleRepository;
    private final MethodMockRuleRepository methodMockRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final EnvironmentRepository environmentRepository;
    private final AuthMode authMode;

    public ProjectGuard(ProjectRepository projectRepository,
                        HttpMockRuleRepository httpMockRuleRepository,
                        MethodMockRuleRepository methodMockRuleRepository,
                        MqTopicRepository mqTopicRepository,
                        MqRuleRepository mqRuleRepository,
                        EnvironmentRepository environmentRepository,
                        AuthMode authMode) {
        this.projectRepository = projectRepository;
        this.httpMockRuleRepository = httpMockRuleRepository;
        this.methodMockRuleRepository = methodMockRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.environmentRepository = environmentRepository;
        this.authMode = authMode;
    }

    public Project requireProject(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new NotFoundException("Project " + projectId + " not found"));
        // Local single-user mode has no cross-user/cross-project authorization boundary.
        if (authMode.isEnabled() && !CurrentUser.username().equals(project.getOwner())) {
            throw new AccessDeniedException("Project " + projectId + " is not accessible for the current user");
        }
        return project;
    }

    public HttpMockRule requireHttpRule(Long ruleId) {
        HttpMockRule rule = httpMockRuleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        requireProject(rule.getProjectId());
        return rule;
    }

    public MethodMockRule requireMethodRule(Long ruleId) {
        MethodMockRule rule = methodMockRuleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        requireProject(rule.getProjectId());
        return rule;
    }

    public MqTopic requireMqTopic(Long topicId) {
        MqTopic topic = mqTopicRepository.findById(topicId)
                .orElseThrow(() -> new NotFoundException("MQ topic " + topicId + " not found"));
        requireProject(topic.getProjectId());
        return topic;
    }

    public MqRule requireMqRule(Long ruleId) {
        MqRule rule = mqRuleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
        requireMqTopic(rule.getTopicId());
        return rule;
    }

    public Environment requireEnvironment(Long environmentId) {
        Environment environment = environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
        requireProject(environment.getProjectId());
        return environment;
    }
}
