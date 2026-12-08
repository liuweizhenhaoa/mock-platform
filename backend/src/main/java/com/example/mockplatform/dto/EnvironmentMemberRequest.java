package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Explicit grant on one shared environment. Grants never apply to personal (PRIVATE) environments.
 */
public record EnvironmentMemberRequest(
        @NotBlank
        @Size(max = 128)
        String username,
        @NotBlank
        @Size(max = 16)
        String permission
) {
}
