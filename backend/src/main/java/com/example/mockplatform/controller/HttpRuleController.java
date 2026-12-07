package com.example.mockplatform.controller;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api")
public class HttpRuleController {

    private final HttpRuleService ruleService;
    private final ProjectGuard projectGuard;

    public HttpRuleController(HttpRuleService ruleService, ProjectGuard projectGuard) {
        this.ruleService = ruleService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/http-rules")
    public List<HttpMockRule> list(@PathVariable Long projectId,
                                   @RequestParam(required = false) String environment) {
        projectGuard.requireProject(projectId);
        return ruleService.list(projectId, environment);
    }

    @PostMapping("/projects/{projectId}/http-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule create(@PathVariable Long projectId, @Valid @RequestBody HttpRuleRequest request) {
        projectGuard.requireProject(projectId);
        return ruleService.create(projectId, request);
    }

    @PutMapping("/http-rules/{ruleId}")
    public HttpMockRule update(@PathVariable Long ruleId, @Valid @RequestBody HttpRuleRequest request) {
        projectGuard.requireHttpRule(ruleId);
        return ruleService.update(ruleId, request);
    }

    @DeleteMapping("/http-rules/{ruleId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long ruleId) {
        projectGuard.requireHttpRule(ruleId);
        ruleService.delete(ruleId);
    }
}
