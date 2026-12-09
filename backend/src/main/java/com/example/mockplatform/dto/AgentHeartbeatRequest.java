package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

public record AgentHeartbeatRequest(
        @NotBlank @Size(max = 64) String projectCode,
        @NotBlank @Size(max = 64) String agentId,
        @Size(max = 128) String instanceId,
        Long pid,
        @Size(max = 255) String hostname,
        Instant startedAt,
        Instant lastRefreshAt,
        Integer heartbeatSeconds,
        Integer loadedRules,
        Integer instrumentedClasses,
        @Size(max = 64) String version,
        @Size(max = 64) String environment,
        List<AgentRuleStatus> ruleStatuses
) {
}
