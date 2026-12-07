package com.example.mockplatform.dto;

import java.time.Instant;
import java.util.List;

public record AgentStatusView(
        Long id,
        Long projectId,
        String agentId,
        String environment,
        Long pid,
        String host,
        Instant startedAt,
        Instant lastHeartbeatAt,
        Instant lastRefreshAt,
        long lastHeartbeatAgeSeconds,
        long ttlSeconds,
        boolean online,
        String offlineReason,
        Integer loadedRules,
        Integer instrumentedClasses,
        String version,
        List<AgentRuleStatus> ruleStatuses
) {
}
