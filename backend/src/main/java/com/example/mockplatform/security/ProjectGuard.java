package com.example.mockplatform.security;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.service.ProjectService;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves a requested resource back to its project and environment, then enforces the
 * project/environment permission matrix from {@link AccessControlService}.
 *
 * <p>Route-level helpers keep controllers small: rule ids are never trusted alone; they always
 * resolve through the topic/project first.</p>
 */
@Component
public class ProjectGuard {

    private final AccessControlService accessControl;
    private final ProjectService projectService;
    private final HttpMockRuleRepository httpMockRuleRepository;
    private final MethodMockRuleRepository methodMockRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final EnvironmentRepository environmentRepository;
    private final RecycleBinItemRepository recycleBinItemRepository;

    public ProjectGuard(AccessControlService accessControl,
                        ProjectService projectService,
                        HttpMockRuleRepository httpMockRuleRepository,
                        MethodMockRuleRepository methodMockRuleRepository,
                        MqTopicRepository mqTopicRepository,
                        MqRuleRepository mqRuleRepository,
                        EnvironmentRepository environmentRepository,
                        RecycleBinItemRepository recycleBinItemRepository) {
        this.accessControl = accessControl;
        this.projectService = projectService;
        this.httpMockRuleRepository = httpMockRuleRepository;
        this.methodMockRuleRepository = methodMockRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.environmentRepository = environmentRepository;
        this.recycleBinItemRepository = recycleBinItemRepository;
    }

    public AccessControlService access() {
        return accessControl;
    }

    public Project requireProject(Long projectId) {
        return accessControl.requireProject(projectId);
    }

    public Project requireProjectOwner(Long projectId) {
        return accessControl.requireProjectOwner(projectId);
    }

    public Project requireProjectEditor(Long projectId) {
        return accessControl.requireProjectEditor(projectId);
    }

    public boolean hasFullEnvironmentAccess(Long projectId) {
        return accessControl.hasFullEnvironmentAccess(requireProject(projectId));
    }

    public List<Environment> listAccessibleEnvironments(Long projectId) {
        return accessControl.listAccessibleEnvironments(requireProject(projectId));
    }

    /** Environment read access. */
    public Environment requireEnvironment(Long environmentId) {
        Environment environment = environmentById(environmentId);
        Project project = requireProject(environment.getProjectId());
        return accessControl.requireEnvironmentAccess(project, environment, AccessLevel.VIEW);
    }

    /** Rename/delete an environment. */
    public Environment requireEnvironmentManage(Long environmentId) {
        Environment environment = environmentById(environmentId);
        Project project = requireProject(environment.getProjectId());
        return accessControl.requireEnvironmentAccess(project, environment, AccessLevel.MANAGE);
    }

    public Environment requireEnvironmentCode(Long projectId, String environmentCode, AccessLevel required) {
        Project project = requireProject(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        return accessControl.requireEnvironmentAccess(project, environment, required);
    }

    /**
     * Environment referenced by a create request. A null id selects the default environment.
     * A foreign project's environment keeps the legacy 400 contract of ProjectService.
     */
    public Environment requireRequestedEnvironment(Long projectId, Long environmentId, AccessLevel required) {
        if (environmentId == null) {
            return requireEnvironmentCode(projectId, null, required);
        }
        Environment environment = environmentById(environmentId);
        return accessControl.requireEnvironmentAccess(requireProject(projectId), environment, required);
    }

    /** Update/delete of an HTTP rule requires write access on its environment. */
    public HttpMockRule requireHttpRule(Long ruleId) {
        HttpMockRule rule = httpMockRuleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        Project project = requireProject(rule.getProjectId());
        accessControl.requireEnvironmentId(project, rule.getEnvironmentId(), AccessLevel.EDIT);
        return rule;
    }

    public MethodMockRule requireMethodRule(Long ruleId) {
        MethodMockRule rule = methodMockRuleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        Project project = requireProject(rule.getProjectId());
        accessControl.requireEnvironmentId(project, rule.getEnvironmentId(), AccessLevel.EDIT);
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
        MqTopic topic = requireMqTopic(rule.getTopicId());
        accessControl.requireEnvironmentId(requireProject(topic.getProjectId()),
                rule.getEnvironmentId(), AccessLevel.EDIT);
        return rule;
    }

    /** Recycle-bin list/restore/purge: visibility follows the environment the rule belonged to. */
    public RecycleBinItem requireRecycleItem(Long projectId, Long itemId, AccessLevel required) {
        RecycleBinItem item = recycleBinItemRepository.findById(itemId)
                .filter(entry -> projectId.equals(entry.getProjectId()))
                .orElseThrow(() -> new NotFoundException("Recycle item " + itemId + " not found"));
        if (item.getEnvironmentId() != null) {
            accessControl.requireEnvironmentId(requireProject(projectId), item.getEnvironmentId(), required);
        }
        return item;
    }

    /**
     * Version/history and collaboration routes address rules by the generic
     * {@code resourceType + ruleId} pair. Resolve the live rule and enforce its environment.
     */
    public Environment requireRuleAccess(Long projectId, String resourceType, Long ruleId, AccessLevel required) {
        Project project = requireProject(projectId);
        String type = normalizeType(resourceType);
        Long environmentId = switch (type) {
            case "HTTP_RULE" -> httpMockRuleRepository.findById(ruleId)
                    .filter(rule -> Objects.equals(projectId, rule.getProjectId()))
                    .map(HttpMockRule::getEnvironmentId)
                    .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
            case "METHOD_RULE" -> methodMockRuleRepository.findById(ruleId)
                    .filter(rule -> Objects.equals(projectId, rule.getProjectId()))
                    .map(MethodMockRule::getEnvironmentId)
                    .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
            case "MQ_RULE" -> {
                MqRule rule = mqRuleRepository.findById(ruleId)
                        .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
                MqTopic topic = mqTopicRepository.findById(rule.getTopicId())
                        .orElseThrow(() -> new NotFoundException("MQ topic " + rule.getTopicId() + " not found"));
                if (!Objects.equals(projectId, topic.getProjectId())) {
                    throw new NotFoundException("MQ rule " + ruleId + " not found");
                }
                yield rule.getEnvironmentId();
            }
            default -> throw new IllegalArgumentException("Unsupported rule type: " + resourceType);
        };
        return accessControl.requireEnvironmentId(project, environmentId, required);
    }

    public List<String> accessibleEnvironmentCodes(Long projectId) {
        return listAccessibleEnvironments(projectId).stream().map(Environment::getCode).toList();
    }

    public List<Long> accessibleEnvironmentIds(Long projectId) {
        return listAccessibleEnvironments(projectId).stream().map(Environment::getId).toList();
    }

    /**
     * Drops rows bound to environments the caller cannot see. Used by project-wide lists that do
     * not take an explicit environment filter, so a member never observes another user's personal
     * environment through a rule name or count.
     */
    public <T> List<T> filterByAccessibleEnvironment(Long projectId, List<T> items,
                                                     Function<T, Long> environmentId) {
        Project project = requireProject(projectId);
        if (accessControl.hasFullEnvironmentAccess(project)) {
            return items;
        }
        Set<Long> visible = accessControl.listAccessibleEnvironments(project).stream()
                .map(Environment::getId)
                .collect(Collectors.toSet());
        return items.stream()
                .filter(item -> visible.contains(environmentId.apply(item)))
                .toList();
    }

    /** Unknown environments stay 404 even for project owners. */
    public Environment requireEnvironmentByCodeForRead(Long projectId, String environmentCode) {
        return requireEnvironmentCode(projectId, environmentCode, AccessLevel.VIEW);
    }

    public Environment requireEnvironmentByCodeForWrite(Long projectId, String environmentCode) {
        return requireEnvironmentCode(projectId, environmentCode, AccessLevel.EDIT);
    }

    /**
     * Observability filters may legitimately reference a code that does not exist: the invocation
     * log records the requested code for ENV_NOT_FOUND diagnostics. Existing environments still
     * require VIEW, so a private environment of another user stays hidden.
     */
    public void requireExistingEnvironmentCodeForRead(Long projectId, String environmentCode) {
        Project project = requireProject(projectId);
        if (accessControl.hasFullEnvironmentAccess(project)) {
            return;
        }
        environmentRepository.findByProjectIdAndCode(projectId, environmentCode)
                .ifPresent(environment ->
                        accessControl.requireEnvironmentAccess(project, environment, AccessLevel.VIEW));
    }

    private Environment environmentById(Long environmentId) {
        return environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
    }

    private String normalizeType(String resourceType) {
        if (resourceType == null) {
            throw new IllegalArgumentException("Unsupported rule type: null");
        }
        String type = resourceType.trim().toUpperCase();
        return switch (type) {
            case "HTTP" -> "HTTP_RULE";
            case "METHOD" -> "METHOD_RULE";
            case "MQ" -> "MQ_RULE";
            default -> type;
        };
    }
}
