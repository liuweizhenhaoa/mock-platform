package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MethodRuleCloneRequest;
import com.example.mockplatform.dto.MethodRuleEvaluateRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.MethodEvaluationService;
import com.example.mockplatform.service.MethodRuleService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class MethodRuleController {

    private final MethodRuleService ruleService;
    private final ProjectGuard projectGuard;
    private final MethodEvaluationService methodEvaluationService;

    public MethodRuleController(MethodRuleService ruleService,
                                ProjectGuard projectGuard,
                                MethodEvaluationService methodEvaluationService) {
        this.ruleService = ruleService;
        this.projectGuard = projectGuard;
        this.methodEvaluationService = methodEvaluationService;
    }

    @GetMapping("/projects/{projectId}/method-rules")
    public List<MethodMockRule> list(@PathVariable Long projectId,
                                     @RequestParam(required = false) String environment) {
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            return ruleService.list(projectId, environment);
        }
        return projectGuard.filterByAccessibleEnvironment(projectId,
                ruleService.list(projectId, null), MethodMockRule::getEnvironmentId);
    }

    /**
     * 试推演：把一次「假装发生」的方法调用按当前环境已保存的规则跑一遍共享的
     * {@link MethodEvaluationService}，回答「会不会命中、命中哪条、为什么没中、返回什么」。
     * 与日志页「重新推演」同一引擎、同一行形状（kind/mode/wouldMatch/candidates…），
     * 因此不需要已有日志也能验证规则；纯只读，不写调用日志。
     */
    @PostMapping("/projects/{projectId}/method-rules/evaluate")
    public Map<String, Object> evaluate(@PathVariable Long projectId,
                                        @Valid @RequestBody MethodRuleEvaluateRequest request) {
        Environment environment = projectGuard.requireEnvironmentCode(
                projectId, request.environment(), AccessLevel.VIEW);
        String className = request.className().trim();
        String methodName = request.methodName().trim();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("replayable", true);
        result.put("kind", "METHOD");
        result.putAll(methodEvaluationService.dryRun(
                projectId, environment.getId(), className, methodName, request.args()));
        result.put("target", className + "#" + methodName);
        result.put("environment", environment.getCode());
        result.put("replayedAt", Instant.now().toString());
        result.put("note", "按当前环境已保存的规则推演，不产生调用日志；要让真实方法被 mock，请触发目标应用的调用");
        return result;
    }

    @PostMapping("/projects/{projectId}/method-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public MethodMockRule create(@PathVariable Long projectId, @Valid @RequestBody MethodRuleRequest request,
                                 @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireRequestedEnvironment(projectId, request.environmentId(), AccessLevel.EDIT);
        return ruleService.create(projectId, request, force, null);
    }

    @PutMapping("/method-rules/{ruleId}")
    public MethodMockRule update(@PathVariable Long ruleId, @Valid @RequestBody MethodRuleRequest request,
                                 @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireMethodRule(ruleId);
        return ruleService.update(ruleId, request, force, null);
    }

    @PostMapping("/method-rules/{ruleId}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public MethodMockRule clone(@PathVariable Long ruleId,
                                @Valid @RequestBody(required = false) MethodRuleCloneRequest request) {
        MethodMockRule source = projectGuard.requireMethodRule(ruleId);
        Long targetEnvironmentId = request == null ? null : request.environmentId();
        projectGuard.requireRequestedEnvironment(source.getProjectId(),
                targetEnvironmentId == null ? source.getEnvironmentId() : targetEnvironmentId,
                AccessLevel.EDIT);
        return ruleService.clone(ruleId,
                request == null ? new MethodRuleCloneRequest(null, null) : request);
    }

    @DeleteMapping("/method-rules/{ruleId}")
    public Map<String, Object> delete(@PathVariable Long ruleId) {
        projectGuard.requireMethodRule(ruleId);
        return Map.of("recycleItemId", ruleService.delete(ruleId));
    }
}
