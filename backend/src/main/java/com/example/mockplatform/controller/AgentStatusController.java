package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentStatusView;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.AgentStatusService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/projects/{projectId}/agents")
public class AgentStatusController {

    private final AgentStatusService agentStatusService;
    private final ProjectGuard projectGuard;

    public AgentStatusController(AgentStatusService agentStatusService, ProjectGuard projectGuard) {
        this.agentStatusService = agentStatusService;
        this.projectGuard = projectGuard;
    }

    /**
     * Online is derived from lastHeartbeatAt + TTL. An empty list means no agent has ever
     * reported for this project (the UI shows "未接入"), which is distinct from a row whose
     * heartbeat has timed out ("心跳超时").
     */
    @GetMapping
    public List<AgentStatusView> list(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        return agentStatusService.list(projectId);
    }
}
