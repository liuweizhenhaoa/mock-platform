package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class MethodRuleService {

    private final MethodMockRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;

    public MethodRuleService(MethodMockRuleRepository ruleRepository,
                             ProjectRepository projectRepository,
                             ProjectService projectService,
                             JsonSupport jsonSupport) {
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public List<MethodMockRule> list(Long projectId, String environmentCode) {
        projectService.get(projectId);
        if (environmentCode == null || environmentCode.isBlank()) {
            return ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId);
        }
        Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
        return ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId);
    }

    @Transactional
    public MethodMockRule create(Long projectId, MethodRuleRequest request) {
        projectService.get(projectId);
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        rule.setSource(AnnotationRuleService.SOURCE_MANUAL);
        rule.setAnnotationConfirmed(true);
        apply(rule, projectId, request, null);
        return ruleRepository.save(rule);
    }

    @Transactional
    public MethodMockRule update(Long ruleId, MethodRuleRequest request) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        apply(rule, rule.getProjectId(), request, rule.getEnvironmentId());
        return ruleRepository.save(rule);
    }

    @Transactional
    public void delete(Long ruleId) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        ruleRepository.delete(rule);
    }

    /**
     * Loads only the rules of the Agent's environment. A missing environment selects the project
     * default; an unknown environment is a hard error so the Agent never silently loads rules
     * from another environment.
     */
    @Transactional
    public List<AgentRule> rulesForAgent(String projectCode, String environmentCode) {
        Project project = projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException("Project code '" + projectCode + "' not found"));
        Long environmentId = projectService.resolveEnvironment(project.getId(), environmentCode).getId();
        return ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(project.getId(), environmentId)
                .stream()
                .map(r -> new AgentRule(r.getId(), displayName(r), r.getClassName(), r.getMethodName(),
                        r.getParamTypes(), r.getArgMatchType(), r.getArgMatchValue(), r.getReturnJson()))
                .toList();
    }

    /**
     * Method rules have no dedicated name column, so the agent receives a stable display label
     * built from the signature and the argument match condition. It ends up in invocation logs.
     */
    private String displayName(MethodMockRule rule) {
        String match = rule.getArgMatchType();
        if (rule.getArgMatchValue() == null || rule.getArgMatchValue().isBlank()) {
            return rule.getMethodName() + " [" + match + "]";
        }
        return rule.getMethodName() + " [" + match + "=" + rule.getArgMatchValue() + "]";
    }

    private void apply(MethodMockRule rule, Long projectId, MethodRuleRequest request,
                       Long existingEnvironmentId) {
        boolean annotationRule = AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource());
        String newClassName = request.className().trim();
        String newMethodName = request.methodName().trim();
        if (annotationRule && rule.getClassName() != null
                && (!newClassName.equals(rule.getClassName()) || !newMethodName.equals(rule.getMethodName()))) {
            throw new IllegalArgumentException("注解规则的类名/方法名由代码决定，不能在此修改");
        }
        if (annotationRule && request.environmentId() != null && rule.getEnvironmentId() != null
                && !request.environmentId().equals(rule.getEnvironmentId())) {
            throw new IllegalArgumentException("注解规则必须保留在原环境；请在对应环境重新扫描");
        }

        String matchType = request.argMatchType().trim().toUpperCase();
        String matchValue = request.argMatchValue();
        if (!"NONE".equals(matchType)) {
            if (matchValue == null || matchValue.isBlank()) {
                throw new IllegalArgumentException("argMatchValue is required when argMatchType is " + matchType);
            }
            if ("REGEX".equals(matchType)) {
                try {
                    Pattern.compile(matchValue);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("Invalid regex in argMatchValue: " + e.getDescription());
                }
            }
        } else {
            matchValue = null;
        }
        jsonSupport.requireValidJson(request.returnJson(), "returnJson");

        boolean confirm = Boolean.TRUE.equals(request.confirmAnnotation());
        if (annotationRule && confirm && rule.getReturnType() != null
                && !Boolean.TRUE.equals(rule.getAnnotationValueProvided())
                && PlaceholderReturnGenerator.isPlaceholder(request.returnJson(), rule.getReturnType())) {
            throw new IllegalArgumentException("请先填写确认后的返回值，不能直接启用占位草稿");
        }

        boolean codeChanged = rule.getClassName() != null
                && (!newClassName.equals(rule.getClassName()) || !newMethodName.equals(rule.getMethodName()));
        Long oldEnvironmentId = rule.getEnvironmentId();

        rule.setClassName(newClassName);
        rule.setMethodName(newMethodName);
        rule.setArgMatchType(matchType);
        rule.setArgMatchValue(matchValue);
        rule.setReturnJson(request.returnJson());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        boolean enabled = request.enabled() == null || request.enabled();
        Long environmentId;
        if (request.environmentId() != null) {
            environmentId = projectService.requireProjectEnvironment(projectId, request.environmentId()).getId();
        } else if (existingEnvironmentId != null) {
            environmentId = existingEnvironmentId;
        } else {
            environmentId = projectService.ensureDefaultEnvironment(projectId).getId();
        }
        rule.setEnvironmentId(environmentId);
        boolean environmentChanged = oldEnvironmentId != null && !oldEnvironmentId.equals(environmentId);

        if (annotationRule) {
            if (confirm) {
                rule.setAnnotationConfirmed(true);
            }
            if (enabled && AnnotationRuleService.STATE_ORPHANED.equals(rule.getAnnotationState())) {
                throw new IllegalArgumentException("注解已从代码移除（孤立规则），请先删除或重新扫描，不能直接启用");
            }
            if (enabled && !Boolean.TRUE.equals(rule.getAnnotationConfirmed())) {
                throw new IllegalArgumentException("注解草稿需人工确认返回值后才能启用");
            }
            if (enabled && rule.getReturnType() != null
                    && !Boolean.TRUE.equals(rule.getAnnotationValueProvided())
                    && PlaceholderReturnGenerator.isPlaceholder(request.returnJson(), rule.getReturnType())) {
                throw new IllegalArgumentException("占位返回值未确认，请填写业务返回值并确认后再启用");
            }
        }
        rule.setEnabled(enabled);

        if (!annotationRule && AnnotationRuleService.STATE_CONFLICT.equals(rule.getAnnotationState())
                && (codeChanged || environmentChanged)) {
            // The linked manual rule no longer targets the annotated method.
            rule.setAnnotationState(null);
            rule.setAgentId(null);
            rule.setAnnotationKey(null);
            rule.setMethodSignature(null);
            rule.setReturnType(null);
            rule.setAnnotationValueProvided(null);
            rule.setLastReportedAt(null);
            rule.setOrphanedAt(null);
        }

        // Saving only performs format validation. Class/method existence is validated by an
        // online Java agent, so a rule is always reset to UNVERIFIED and is never blocked by
        // the absence of an agent.
        rule.setValidationStatus("UNVERIFIED");
        rule.setValidationCode(null);
        rule.setValidationMessage("等待 Agent 校验");
        rule.setValidatedAt(null);
    }
}
