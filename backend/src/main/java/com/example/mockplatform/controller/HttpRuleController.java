package com.example.mockplatform.controller;

import com.example.mockplatform.dto.HttpRuleCloneRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ResponseSequenceService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HttpRuleController {

    private final HttpRuleService ruleService;
    private final ProjectGuard projectGuard;
    private final ResponseSequenceService sequenceService;

    public HttpRuleController(HttpRuleService ruleService, ProjectGuard projectGuard,
                              ResponseSequenceService sequenceService) {
        this.ruleService = ruleService;
        this.projectGuard = projectGuard;
        this.sequenceService = sequenceService;
    }

    @GetMapping("/projects/{projectId}/http-rules")
    public List<HttpMockRule> list(@PathVariable Long projectId,
                                   @RequestParam(required = false) String environment) {
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            return ruleService.list(projectId, environment);
        }
        return projectGuard.filterByAccessibleEnvironment(projectId,
                ruleService.list(projectId, null), HttpMockRule::getEnvironmentId);
    }

    @PostMapping("/projects/{projectId}/http-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule create(@PathVariable Long projectId, @Valid @RequestBody HttpRuleRequest request,
                               @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireRequestedEnvironment(projectId, request.environmentId(), AccessLevel.EDIT);
        return ruleService.create(projectId, request, force, null);
    }

    @PutMapping("/http-rules/{ruleId}")
    public HttpMockRule update(@PathVariable Long ruleId, @Valid @RequestBody HttpRuleRequest request,
                               @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireHttpRule(ruleId);
        return ruleService.update(ruleId, request, force, null);
    }

    /** Copies a rule; the copy is disabled by default and may target another environment. */
    @PostMapping("/http-rules/{ruleId}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule clone(@PathVariable Long ruleId,
                              @Valid @RequestBody(required = false) HttpRuleCloneRequest request) {
        HttpMockRule source = projectGuard.requireHttpRule(ruleId);
        Long targetEnvironmentId = request == null ? null : request.environmentId();
        projectGuard.requireRequestedEnvironment(source.getProjectId(),
                targetEnvironmentId == null ? source.getEnvironmentId() : targetEnvironmentId,
                AccessLevel.EDIT);
        return ruleService.clone(ruleId, request == null ? new HttpRuleCloneRequest(null, null, null) : request);
    }

    @GetMapping("/http-rules/{ruleId}/sequence")
    public Map<String, Object> sequenceState(@PathVariable Long ruleId) {
        return sequenceService.state(projectGuard.requireHttpRule(ruleId));
    }

    /** Clears the in-memory call counter; the sequence steps themselves are untouched. */
    @PostMapping("/http-rules/{ruleId}/sequence/reset")
    public Map<String, Object> resetSequence(@PathVariable Long ruleId) {
        return sequenceService.reset(projectGuard.requireHttpRule(ruleId));
    }

    @DeleteMapping("/http-rules/{ruleId}")
    public Map<String, Object> delete(@PathVariable Long ruleId) {
        projectGuard.requireHttpRule(ruleId);
        return Map.of("recycleItemId", ruleService.delete(ruleId));
    }
}
