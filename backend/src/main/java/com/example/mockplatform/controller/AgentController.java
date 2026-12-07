package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentHitRequest;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.AgentTokenAuth;
import com.example.mockplatform.service.LogService;
import com.example.mockplatform.service.MethodRuleService;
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

    public AgentController(MethodRuleService methodRuleService,
                           ProjectRepository projectRepository,
                           LogService logService,
                           AgentTokenAuth agentTokenAuth) {
        this.methodRuleService = methodRuleService;
        this.projectRepository = projectRepository;
        this.logService = logService;
        this.agentTokenAuth = agentTokenAuth;
    }

    @GetMapping("/rules")
    public List<AgentRule> rules(@RequestParam String projectCode,
                                 @RequestHeader(value = "X-Agent-Token", required = false) String headerToken,
                                 @RequestParam(value = "token", required = false) String paramToken) {
        Project project = agentTokenAuth.requireProject(projectCode);
        agentTokenAuth.verify(project, token(headerToken, paramToken));
        return methodRuleService.rulesForAgent(projectCode);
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
        logService.record(project.getId(), "METHOD",
                request.className() + "#" + request.methodName(),
                request.ruleId() != null,
                request.args(), request.returned(), 0);
    }

    private static String token(String headerToken, String paramToken) {
        return headerToken != null && !headerToken.isBlank() ? headerToken : paramToken;
    }
}
