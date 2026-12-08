package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.AgentHeartbeatRequest;
import com.example.mockplatform.dto.AgentHitRequest;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.dto.AnnotationReportResult;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.AgentTokenAuth;
import com.example.mockplatform.security.LoopbackAddress;
import com.example.mockplatform.service.AgentStatusService;
import com.example.mockplatform.service.AnnotationRuleService;
import com.example.mockplatform.service.JsonSupport;
import com.example.mockplatform.service.LogSanitizer;
import com.example.mockplatform.service.LogService;
import com.example.mockplatform.service.MethodRuleService;
import com.example.mockplatform.service.ProjectService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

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
    private final ProjectRepository projectRepository;
    private final LogService logService;
    private final AgentTokenAuth agentTokenAuth;
    private final AgentStatusService agentStatusService;
    private final ProjectService projectService;
    private final AnnotationRuleService annotationRuleService;
    private final MethodMockRuleRepository methodRuleRepository;
    private final JsonSupport jsonSupport;

    public AgentController(MethodRuleService methodRuleService,
                           ProjectRepository projectRepository,
                           LogService logService,
                           AgentTokenAuth agentTokenAuth,
                           AgentStatusService agentStatusService,
                           ProjectService projectService,
                           AnnotationRuleService annotationRuleService,
                           MethodMockRuleRepository methodRuleRepository,
                           JsonSupport jsonSupport) {
        this.methodRuleService = methodRuleService;
        this.projectRepository = projectRepository;
        this.logService = logService;
        this.agentTokenAuth = agentTokenAuth;
        this.agentStatusService = agentStatusService;
        this.projectService = projectService;
        this.annotationRuleService = annotationRuleService;
        this.methodRuleRepository = methodRuleRepository;
        this.jsonSupport = jsonSupport;
    }

    @GetMapping("/rules")
    public List<AgentRule> rules(@RequestParam String projectCode,
                                 @RequestParam(required = false) String environment,
                                 @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                                 @RequestParam(value = "token", required = false) String paramToken,
                                 HttpServletRequest httpRequest,
                                 HttpServletResponse response) {
        Project project = agentTokenAuth.requireProject(projectCode);
        Environment target = projectService.resolveEnvironment(project.getId(), environment);
        markTokenMode(response, verify(project, target, headerToken, paramToken, httpRequest));
        return methodRuleService.rulesForAgent(projectCode, environment);
    }

    @PostMapping("/heartbeat")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void heartbeat(@Valid @RequestBody AgentHeartbeatRequest request,
                          @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                          @RequestParam(value = "token", required = false) String paramToken,
                          HttpServletRequest httpRequest,
                          HttpServletResponse response) {
        Project project = agentTokenAuth.requireProject(request.projectCode());
        Environment target = projectService.resolveEnvironment(project.getId(), request.environment());
        markTokenMode(response, verify(project, target, headerToken, paramToken, httpRequest));
        agentStatusService.heartbeat(project, request);
    }

    @PostMapping("/annotations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AnnotationReportResult annotations(@Valid @RequestBody AgentAnnotationReport request,
                                              @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                                              @RequestParam(value = "token", required = false) String paramToken,
                                              HttpServletRequest httpRequest,
                                              HttpServletResponse response) {
        Project project = agentTokenAuth.requireProject(request.projectCode());
        Environment target = projectService.resolveEnvironment(project.getId(), request.environment());
        markTokenMode(response, verify(project, target, headerToken, paramToken, httpRequest));
        return annotationRuleService.report(project, request);
    }

    @PostMapping("/hits")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void hit(@RequestBody AgentHitRequest request,
                    @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                    @RequestParam(value = "token", required = false) String paramToken,
                    HttpServletRequest httpRequest,
                    HttpServletResponse response) {
        if (request.projectCode() == null) {
            return;
        }
        Project project = agentTokenAuth.requireProject(request.projectCode());
        Environment environment = projectService.resolveEnvironment(project.getId(), request.environment());
        markTokenMode(response, verify(project, environment, headerToken, paramToken, httpRequest));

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
                null, null, null, diagnostics);
    }

    /**
     * Validates the agent credential, allowing an omitted token only when the request comes from
     * loopback while the platform runs in local no-login mode.
     */
    private AgentTokenAuth.Verification verify(Project project, Environment environment,
                                               String headerToken, String paramToken,
                                               HttpServletRequest httpRequest) {
        boolean loopbackRequest = LoopbackAddress.isRemoteAddress(httpRequest.getRemoteAddr());
        return agentTokenAuth.verify(project, environment, token(headerToken, paramToken), loopbackRequest);
    }

    /** Mirrors the mock token headers so clients can spot deprecated credentials. */
    private void markTokenMode(HttpServletResponse response, AgentTokenAuth.Verification verification) {
        response.setHeader("X-Agent-Token-Mode", verification.mode());
        if (verification.legacyProjectToken()) {
            response.setHeader("X-Agent-Token-Deprecated", "true");
        }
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

    private static String token(String headerToken, String paramToken) {
        return headerToken != null && !headerToken.isBlank() ? headerToken : paramToken;
    }
}
