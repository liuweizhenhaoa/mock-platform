package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentRetentionInfo;
import com.example.mockplatform.dto.AgentStatusView;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.AgentStatusService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    /**
     * 探针离线历史的自动清理口径（保留天数 / 是否启用 / 每日时点），供容量提示使用；
     * 记录数本身前端已从 list 得到，这里不重复统计。
     */
    @GetMapping("/retention")
    public AgentRetentionInfo retention(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        return agentStatusService.retentionInfo();
    }

    /**
     * Manual "重新校验" from the Agent page. Queues the rules for the agent's next refresh;
     * an offline agent simply leaves them in UNVERIFIED until it reconnects.
     */
    @PostMapping("/revalidate")
    public Map<String, Object> revalidate(@PathVariable Long projectId,
                                          @RequestParam(required = false) String environment) {
        projectGuard.requireProject(projectId);
        int requested = agentStatusService.revalidate(projectId, environment);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requested", requested);
        result.put("environment", environment == null || environment.isBlank() ? "default" : environment);
        return result;
    }
}
