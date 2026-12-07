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
    public List<MethodMockRule> list(Long projectId) {
        projectService.get(projectId);
        return ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId);
    }

    @Transactional
    public MethodMockRule create(Long projectId, MethodRuleRequest request) {
        projectService.get(projectId);
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        apply(rule, request);
        return ruleRepository.save(rule);
    }

    @Transactional
    public MethodMockRule update(Long ruleId, MethodRuleRequest request) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        apply(rule, request);
        return ruleRepository.save(rule);
    }

    @Transactional
    public void delete(Long ruleId) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        ruleRepository.delete(rule);
    }

    @Transactional(readOnly = true)
    public List<AgentRule> rulesForAgent(String projectCode) {
        Project project = projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException("Project code '" + projectCode + "' not found"));
        return ruleRepository.findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(project.getId()).stream()
                .map(r -> new AgentRule(r.getId(), displayName(r), r.getClassName(), r.getMethodName(),
                        r.getArgMatchType(), r.getArgMatchValue(), r.getReturnJson()))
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

    private void apply(MethodMockRule rule, MethodRuleRequest request) {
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

        rule.setClassName(request.className().trim());
        rule.setMethodName(request.methodName().trim());
        rule.setArgMatchType(matchType);
        rule.setArgMatchValue(matchValue);
        rule.setReturnJson(request.returnJson());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        rule.setEnabled(request.enabled() == null || request.enabled());

        // Saving only performs format validation. Class/method existence is validated by an
        // online Java agent, so a rule is always reset to UNVERIFIED and is never blocked by
        // the absence of an agent.
        rule.setValidationStatus("UNVERIFIED");
        rule.setValidationCode(null);
        rule.setValidationMessage("等待 Agent 校验");
        rule.setValidatedAt(null);
    }
}
