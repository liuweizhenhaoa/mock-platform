package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Graceful shutdown report. The instanceId guard prevents a delayed hook from one JVM from
 * marking a newer restart of the same logical agent offline.
 */
public record AgentOfflineRequest(
        @NotBlank @Size(max = 64) String projectCode,
        @NotBlank @Size(max = 64) String agentId,
        @Size(max = 128) String instanceId,
        @Size(max = 64) String environment
) {
}
