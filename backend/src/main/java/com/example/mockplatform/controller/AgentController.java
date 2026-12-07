package com.example.mockplatform.controller;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentHitRequest;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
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

    public AgentController(MethodRuleService methodRuleService,
                           ProjectRepository projectRepository,
                           LogService logService) {
        this.methodRuleService = methodRuleService;
        this.projectRepository = projectRepository;
        this.logService = logService;
    }

    @GetMapping("/rules")
    public List<AgentRule> rules(@RequestParam String projectCode) {
        return methodRuleService.rulesForAgent(projectCode);
    }

    @PostMapping("/hits")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public void hit(@RequestBody AgentHitRequest request) {
        if (request.projectCode() == null) {
            return;
        }
        Project project = projectRepository.findByCode(request.projectCode())
                .orElseThrow(() -> new NotFoundException("Project code '" + request.projectCode() + "' not found"));
        logService.record(project.getId(), "METHOD",
                request.className() + "#" + request.methodName(),
                request.ruleId() != null,
                request.args(), request.returned(), 0);
    }
}
