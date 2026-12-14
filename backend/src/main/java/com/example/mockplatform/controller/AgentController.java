package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.AgentHeartbeatRequest;
import com.example.mockplatform.dto.AgentHitRequest;
import com.example.mockplatform.dto.AgentHttpRule;
import com.example.mockplatform.dto.AgentOfflineRequest;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.dto.AgentRecordingUpload;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AnnotationReportResult;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.AgentStatusService;
import com.example.mockplatform.service.AnnotationRuleService;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.JsonSupport;
import com.example.mockplatform.service.LogSanitizer;
import com.example.mockplatform.service.LogService;
import com.example.mockplatform.service.MethodRuleService;
import com.example.mockplatform.service.ProductionGuard;
import com.example.mockplatform.service.ProjectService;
import com.example.mockplatform.service.RecordingService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final int CANDIDATE_LIMIT = 10;
    private static final int DIAGNOSTIC_VALUE_LIMIT = 200;

    private final MethodRuleService methodRuleService;
    private final HttpRuleService httpRuleService;
    private final ProjectRepository projectRepository;
    private final LogService logService;
    private final AgentStatusService agentStatusService;
    private final ProjectService projectService;
    private final AnnotationRuleService annotationRuleService;
    private final MethodMockRuleRepository methodRuleRepository;
    private final JsonSupport jsonSupport;
    private final RecordingService recordingService;

    public AgentController(MethodRuleService methodRuleService,
                           HttpRuleService httpRuleService,
                           ProjectRepository projectRepository,
                           LogService logService,
                           AgentStatusService agentStatusService,
                           ProjectService projectService,
                           AnnotationRuleService annotationRuleService,
                           MethodMockRuleRepository methodRuleRepository,
                           JsonSupport jsonSupport,
                           RecordingService recordingService) {
        this.methodRuleService = methodRuleService;
        this.httpRuleService = httpRuleService;
        this.projectRepository = projectRepository;
        this.logService = logService;
        this.agentStatusService = agentStatusService;
        this.projectService = projectService;
        this.annotationRuleService = annotationRuleService;
        this.methodRuleRepository = methodRuleRepository;
        this.jsonSupport = jsonSupport;
        this.recordingService = recordingService;
    }

    @GetMapping("/rules")
    public List<AgentRule> rules(@RequestParam String projectCode,
                                 @RequestParam(required = false) String environment,
                                 @RequestParam(required = false) String agentId,
                                 HttpServletRequest httpRequest,
                                 jakarta.servlet.http.HttpServletResponse response) {
        Project project = requireProject(projectCode);
        // Resolve first so an unknown environment still fails with 404 instead of silently
        // falling back to the default environment.
        Environment resolved = projectService.resolveEnvironment(project.getId(), environment);
        if (!announceMockAllowed(resolved, response)) {
            return List.of();
        }
        // IP targeting uses the TCP peer only. An old agent that omits agentId still receives
        // untargeted rules, but targeted rules stay hidden from it.
        return methodRuleService.rulesForAgent(projectCode, environment,
                httpRequest.getRemoteAddr(), agentId);
    }

    /**
     * Outbound HTTP rules for the agent. Only rules with a targetHost are returned; expiry and
     * environment resolution follow the same semantics as the method-rule endpoint.
     */
    @GetMapping("/http-rules")
    public List<AgentHttpRule> httpRules(@RequestParam String projectCode,
                                         @RequestParam(required = false) String environment,
                                         jakarta.servlet.http.HttpServletResponse response) {
        Project project = requireProject(projectCode);
        Environment resolved = projectService.resolveEnvironment(project.getId(), environment);
        if (!announceMockAllowed(resolved, response)) {
            return List.of();
        }
        return httpRuleService.rulesForAgent(project, environment);
    }

    /**
     * Tells the agent whether mocking is allowed here. Kept as response headers (not a new body
     * shape) so existing agents that expect a JSON array keep working; they simply receive an
     * empty array for a production environment.
     */
    private boolean announceMockAllowed(Environment environment,
                                        jakarta.servlet.http.HttpServletResponse response) {
        boolean allowed = !environment.isProduction();
        response.setHeader("X-Mock-Allowed", Boolean.toString(allowed));
        if (!allowed) {
            response.setHeader("X-Mock-Reason", ProductionGuard.REASON);
        }
        return allowed;
    }

    @PostMapping("/heartbeat")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> heartbeat(@Valid @RequestBody AgentHeartbeatRequest request,
                                         HttpServletRequest httpRequest) {
        Project project = requireProject(request.projectCode());
        Environment environment = projectService.resolveEnvironment(project.getId(), request.environment());
        // The peer address is the only trusted source IP; X-Forwarded-For is deliberately ignored.
        agentStatusService.heartbeat(project, request, httpRequest.getRemoteAddr());
        // Recording is opt-in on the probe; this switch can only pause an opted-in probe.
        return Map.of("recording", recordingService.agentConfig(project, environment));
    }

    /** Redacted outbound captures from a probe whose local recording switch is enabled. */
    @PostMapping("/recordings")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> recordings(@RequestBody AgentRecordingUpload request) {
        Project project = requireProject(request.projectCode());
        Environment environment = projectService.resolveEnvironment(project.getId(), request.environment());
        return recordingService.ingest(project, environment, request);
    }

    /**
     * Graceful shutdown from the agent's shutdown hook. Missing or stale instances are accepted
     * silently so a crash/restart race cannot fail the caller; TTL still covers hard crashes.
     */
    @PostMapping("/offline")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void offline(@Valid @RequestBody AgentOfflineRequest request) {
        Project project = requireProject(request.projectCode());
        projectService.resolveEnvironment(project.getId(), request.environment());
        agentStatusService.offline(project, request);
    }

    @PostMapping("/annotations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AnnotationReportResult annotations(@Valid @RequestBody AgentAnnotationReport request) {
        Project project = requireProject(request.projectCode());
        projectService.resolveEnvironment(project.getId(), request.environment());
        return annotationRuleService.report(project, request);
    }

    @PostMapping("/hits")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void hit(@RequestBody AgentHitRequest request, HttpServletRequest httpRequest) {
        if (request.projectCode() == null) {
            return;
        }
        Project project = requireProject(request.projectCode());
        Environment environment = projectService.resolveEnvironment(project.getId(), request.environment());

        boolean matched = request.matched() != null ? request.matched() : request.ruleId() != null;
        String safeArgs = LogSanitizer.text(request.args());
        String summary = matched
                ? request.returned()
                : "miss: " + (request.missReason() == null ? "UNKNOWN" : request.missReason());
        long durationMs = request.durationMs() == null ? 0 : Math.max(0, request.durationMs());
        String diagnostics = buildDiagnostics(project.getId(), environment.getId(), request, safeArgs, matched);

        logService.recordDetailed(project.getId(), environment.getCode(), "METHOD",
                request.className() + "#" + request.methodName(),
                matched,
                request.ruleId(), request.ruleName(), request.missReason(),
                safeArgs, null, safeArgs, summary, durationMs,
                null, null, null, diagnostics, null, null, httpRequest.getRemoteAddr());
    }

    /**
     * Registration is configured, not credentialed: the agent declares projectCode and the
     * platform resolves it. A missing code is a client error; an unknown code is a 404.
     */
    private Project requireProject(String projectCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing project code");
        }
        return projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException(
                        "Project code '" + projectCode + "' not found"));
    }

    /**
     * Mirrors the agent-side candidate selection so the log can explain "why did my method mock
     * not apply" with the concrete argument condition that failed, not just ARGS_MISMATCH.
     */
    private String buildDiagnostics(Long projectId, Long environmentId, AgentHitRequest request,
                                    String safeArgs, boolean matched) {
        List<MethodMockRule> rules = methodRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId)
                .stream()
                .filter(r -> request.className() != null && request.className().equals(r.getClassName()))
                .filter(r -> request.methodName() != null && request.methodName().equals(r.getMethodName()))
                .toList();

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "METHOD");
        root.put("className", request.className());
        root.put("methodName", request.methodName());
        root.put("args", snippet(safeArgs));
        root.put("totalCandidates", rules.size());
        root.put("matchedRuleId", matched ? request.ruleId() : null);

        List<Map<String, Object>> candidates = new ArrayList<>();
        for (MethodMockRule rule : rules.stream().limit(CANDIDATE_LIMIT).toList()) {
            Map<String, Object> candidate = new LinkedHashMap<>();
            candidate.put("ruleId", rule.getId());
            candidate.put("ruleName", ruleLabel(rule));
            candidate.put("argMatchType", rule.getArgMatchType());
            candidate.put("expected", snippet(rule.getArgMatchValue()));
            candidate.put("actual", snippet(safeArgs));
            candidate.put("priority", rule.getPriority());
            candidate.put("enabled", rule.isEnabled());
            List<Map<String, Object>> failures = new ArrayList<>();
            if (!rule.isEnabled()) {
                failures.add(condition("RULE", "enabled", "true", "false",
                        "规则已停用，不参与匹配"));
            } else {
                String failure = argFailure(rule, safeArgs);
                if (failure != null) {
                    failures.add(condition("ARGS", rule.getArgMatchType(), rule.getArgMatchValue(),
                            safeArgs, "参数条件未满足：" + failure));
                }
            }
            boolean isMatched = matched && rule.getId().equals(request.ruleId());
            candidate.put("matched", isMatched);
            candidate.put("failedConditions", isMatched ? List.of() : failures);
            candidates.add(candidate);
        }
        root.put("candidates", candidates);
        if (rules.isEmpty()) {
            root.put("hint", "当前环境没有匹配该类名/方法名的规则");
        }
        return jsonSupport.write(root);
    }

    private static String argFailure(MethodMockRule rule, String args) {
        String matchType = rule.getArgMatchType() == null ? "NONE" : rule.getArgMatchType().toUpperCase();
        String expected = rule.getArgMatchValue();
        String actual = args == null ? "" : args;
        return switch (matchType) {
            case "NONE" -> null;
            case "EQUALS" -> expected != null && actual.equals(expected)
                    ? null : "需要与期望值完全相等";
            case "CONTAINS" -> expected != null && actual.contains(expected)
                    ? null : "需要包含期望值";
            case "REGEX" -> {
                try {
                    yield expected != null && Pattern.compile(expected).matcher(actual).find()
                            ? null : "正则未命中";
                } catch (RuntimeException e) {
                    yield "正则表达式无效";
                }
            }
            default -> "未知的匹配类型 " + matchType;
        };
    }

    private static String ruleLabel(MethodMockRule rule) {
        String match = rule.getArgMatchType() == null ? "NONE" : rule.getArgMatchType();
        if (rule.getArgMatchValue() == null || rule.getArgMatchValue().isBlank()) {
            return rule.getMethodName() + " [" + match + "]";
        }
        return rule.getMethodName() + " [" + match + "=" + rule.getArgMatchValue() + "]";
    }

    private static Map<String, Object> condition(String type, String key, String expected,
                                                 String actual, String message) {
        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("type", type);
        condition.put("key", key);
        condition.put("expected", snippet(expected));
        condition.put("actual", snippet(actual));
        condition.put("message", message);
        return condition;
    }

    private static String snippet(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= DIAGNOSTIC_VALUE_LIMIT
                ? value : value.substring(0, DIAGNOSTIC_VALUE_LIMIT) + "...";
    }

}
