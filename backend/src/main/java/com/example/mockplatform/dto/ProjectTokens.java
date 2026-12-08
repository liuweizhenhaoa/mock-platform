package com.example.mockplatform.dto;

/**
 * Full token material. Only returned by the explicit GET /api/projects/{id}/tokens
 * endpoint; project lists and all other responses expose masked values.
 */
public record ProjectTokens(
        Long id,
        String code,
        String agentToken,
        String mockToken,
        boolean agentTokenEnabled,
        boolean agentTokenDeprecated,
        String agentTokenScope,
        boolean mockTokenDeprecated,
        String mockTokenScope
) {
}
