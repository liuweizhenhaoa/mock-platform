package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MethodRuleCloneRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.MethodRuleService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class MethodRuleController {

    private final MethodRuleService ruleService;
    private final ProjectGuard projectGuard;

    public MethodRuleController(MethodRuleService ruleService, ProjectGuard projectGuard) {
        this.ruleService = ruleService;
        this.projectGuard = projectGuard;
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
