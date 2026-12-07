package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.AgentHeartbeatRequest;
import com.example.mockplatform.dto.AgentHitRequest;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.dto.AnnotationReportResult;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.AgentTokenAuth;
import com.example.mockplatform.service.AgentStatusService;
import com.example.mockplatform.service.AnnotationRuleService;
import com.example.mockplatform.service.LogSanitizer;
import com.example.mockplatform.service.LogService;
import com.example.mockplatform.service.MethodRuleService;
import com.example.mockplatform.service.ProjectService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private final MethodRuleService methodRuleService;
    private final ProjectRepository projectRepository;
    private final LogService logService;
    private final AgentTokenAuth agentTokenAuth;
    private final AgentStatusService agentStatusService;
    private final ProjectService projectService;
    private final AnnotationRuleService annotationRuleService;

    public AgentController(MethodRuleService methodRuleService,
                           ProjectRepository projectRepository,
                           LogService logService,
                           AgentTokenAuth agentTokenAuth,
                           AgentStatusService agentStatusService,
                           ProjectService projectService,
                           AnnotationRuleService annotationRuleService) {
        this.methodRuleService = methodRuleService;
        this.projectRepository = projectRepository;
        this.logService = logService;
        this.agentTokenAuth = agentTokenAuth;
        this.agentStatusService = agentStatusService;
        this.projectService = projectService;
        this.annotationRuleService = annotationRuleService;
    }

    @GetMapping("/rules")
    public List<AgentRule> rules(@RequestParam String projectCode,
                                 @RequestParam(required = false) String environment,
                                 @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                                 @RequestParam(value = "token", required = false) String paramToken) {
        Project project = agentTokenAuth.requireProject(projectCode);
        agentTokenAuth.verify(project, token(headerToken, paramToken));
        return methodRuleService.rulesForAgent(projectCode, environment);
    }

    @PostMapping("/heartbeat")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void heartbeat(@Valid @RequestBody AgentHeartbeatRequest request,
                          @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                          @RequestParam(value = "token", required = false) String paramToken) {
        Project project = agentTokenAuth.requireProject(request.projectCode());
        agentTokenAuth.verify(project, token(headerToken, paramToken));
        agentStatusService.heartbeat(project, request);
    }

    @PostMapping("/annotations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public AnnotationReportResult annotations(@Valid @RequestBody AgentAnnotationReport request,
                                              @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                                              @RequestParam(value = "token", required = false) String paramToken) {
        Project project = agentTokenAuth.requireProject(request.projectCode());
        agentTokenAuth.verify(project, token(headerToken, paramToken));
        return annotationRuleService.report(project, request);
    }

    @PostMapping("/hits")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void hit(@RequestBody AgentHitRequest request,
                    @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                    @RequestParam(value = "token", required = false) String paramToken) {
        if (request.projectCode() == null) {
            return;
        }
        Project project = agentTokenAuth.requireProject(request.projectCode());
        agentTokenAuth.verify(project, token(headerToken, paramToken));

        boolean matched = request.matched() != null ? request.matched() : request.ruleId() != null;
        String safeArgs = LogSanitizer.text(request.args());
        String summary = matched
                ? request.returned()
                : "miss: " + (request.missReason() == null ? "UNKNOWN" : request.missReason());
        long durationMs = request.durationMs() == null ? 0 : Math.max(0, request.durationMs());
        String environment = projectService.resolveEnvironment(project.getId(), request.environment()).getCode();

        logService.record(project.getId(), environment, "METHOD",
                request.className() + "#" + request.methodName(),
                matched,
                request.ruleId(), request.ruleName(), request.missReason(),
                safeArgs, null, safeArgs, summary, durationMs);
    }

    private static String token(String headerToken, String paramToken) {
        return headerToken != null && !headerToken.isBlank() ? headerToken : paramToken;
    }
}
