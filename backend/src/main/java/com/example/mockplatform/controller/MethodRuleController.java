package com.example.mockplatform.controller;

import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.MethodRuleService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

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
        projectGuard.requireProject(projectId);
        return ruleService.list(projectId, environment);
    }

    @PostMapping("/projects/{projectId}/method-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public MethodMockRule create(@PathVariable Long projectId, @Valid @RequestBody MethodRuleRequest request) {
        projectGuard.requireProject(projectId);
        return ruleService.create(projectId, request);
    }

    @PutMapping("/method-rules/{ruleId}")
    public MethodMockRule update(@PathVariable Long ruleId, @Valid @RequestBody MethodRuleRequest request) {
        projectGuard.requireMethodRule(ruleId);
        return ruleService.update(ruleId, request);
    }

    @DeleteMapping("/method-rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long ruleId) {
        projectGuard.requireMethodRule(ruleId);
        ruleService.delete(ruleId);
    }
}
