package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Service
public class HttpRuleService {

    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "ANY");
    private static final Set<String> BODY_MATCH_TYPES = Set.of("NONE", "EXACT", "CONTAINS", "JSON");
    private static final int MAX_BODY_MATCH_VALUE = 1024 * 1024;

    private final HttpMockRuleRepository ruleRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;

    public HttpRuleService(HttpMockRuleRepository ruleRepository,
                           ProjectService projectService,
                           JsonSupport jsonSupport) {
        this.ruleRepository = ruleRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public List<HttpMockRule> list(Long projectId, String environmentCode) {
        projectService.get(projectId);
        if (environmentCode == null || environmentCode.isBlank()) {
            return ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId);
        }
        Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
        return ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId);
    }

    @Transactional
    public HttpMockRule create(Long projectId, HttpRuleRequest request) {
        projectService.get(projectId);
        HttpMockRule rule = new HttpMockRule();
        rule.setProjectId(projectId);
        apply(rule, projectId, request, null);
        return ruleRepository.save(rule);
    }

    @Transactional
    public HttpMockRule update(Long ruleId, HttpRuleRequest request) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        apply(rule, rule.getProjectId(), request, rule.getEnvironmentId());
        return ruleRepository.save(rule);
    }

    @Transactional
    public void delete(Long ruleId) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        ruleRepository.delete(rule);
    }

    private void apply(HttpMockRule rule, Long projectId, HttpRuleRequest request,
                       Long existingEnvironmentId) {
        String method = request.method().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new IllegalArgumentException("Unsupported HTTP method: " + request.method());
        }
        String path = request.path().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        rule.setName(request.name());
        rule.setPath(path);
        rule.setMethod(method);
        rule.setMatchHeaders(toJson(request.matchHeaders()));
        rule.setMatchQuery(toJson(request.matchQuery()));
        applyBodyMatch(rule, request);
        rule.setStatusCode(request.statusCode() == null ? 200 : request.statusCode());
        rule.setContentType(isBlank(request.contentType()) ? "application/json" : request.contentType());
        rule.setResponseBody(request.responseBody() == null ? "" : request.responseBody());
        rule.setResponseHeaders(ResponseHeaderPolicy.validateAndSanitize(request.responseHeaders()));
        rule.setDelayMs(request.delayMs() == null ? 0 : request.delayMs());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        rule.setEnabled(request.enabled() == null || request.enabled());
        // Rules are always bound to exactly one environment. Omitting environmentId selects the
        // project default; an explicit value must belong to the same project.
        Long environmentId;
        if (request.environmentId() != null) {
            environmentId = projectService.requireProjectEnvironment(projectId, request.environmentId()).getId();
        } else if (existingEnvironmentId != null) {
            // Updating without environmentId must not silently move a rule to the default.
            environmentId = existingEnvironmentId;
        } else {
            environmentId = projectService.ensureDefaultEnvironment(projectId).getId();
        }
        rule.setEnvironmentId(environmentId);
    }

    private void applyBodyMatch(HttpMockRule rule, HttpRuleRequest request) {
        String type = request.bodyMatchType() == null || request.bodyMatchType().isBlank()
                ? "NONE" : request.bodyMatchType().trim().toUpperCase(Locale.ROOT);
        if (!BODY_MATCH_TYPES.contains(type)) {
            throw new IllegalArgumentException(
                    "bodyMatchType must be one of NONE, EXACT, CONTAINS, JSON");
        }
        if ("NONE".equals(type)) {
            rule.setBodyMatchType("NONE");
            rule.setBodyMatchValue(null);
            return;
        }
        String value = request.bodyMatchValue();
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("bodyMatchValue must not be blank when bodyMatchType is " + type);
        }
        if (value.length() > MAX_BODY_MATCH_VALUE) {
            throw new IllegalArgumentException(
                    "bodyMatchValue must be at most " + MAX_BODY_MATCH_VALUE + " characters");
        }
        if ("JSON".equals(type)) {
            jsonSupport.requireValidJson(value, "bodyMatchValue");
        }
        rule.setBodyMatchType(type);
        rule.setBodyMatchValue(value);
    }

    private String toJson(Map<String, String> map) {
        return (map == null || map.isEmpty()) ? null : jsonSupport.write(map);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
