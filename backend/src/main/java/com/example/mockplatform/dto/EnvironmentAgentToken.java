package com.example.mockplatform.dto;

import java.time.Instant;

/**
 * Full environment agent token material. Only returned by the owner-only environment token
 * endpoint; environment lists expose {@code agentTokenMasked} and {@code agentTokenEnabled}.
 */
public record EnvironmentAgentToken(
        Long projectId,
        Long environmentId,
        String environmentCode,
        String environmentName,
        String owner,
        boolean personal,
        boolean defaultEnvironment,
        boolean enabled,
        boolean deprecated,
        String token,
        String tokenMasked,
        Instant updatedAt
) {
}
