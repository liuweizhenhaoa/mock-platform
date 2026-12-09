package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Update payload for an environment. The code is intentionally absent: it is immutable and is
 * the value referenced by clients through {@code X-Mock-Env}.
 */
public record EnvironmentUpdateRequest(
        @NotBlank
        @Size(max = 128)
        String name,
        @Size(max = 512)
        String description,
        /** Null keeps the current/explicit-derived value; an explicit value always wins. */
        Boolean production
) {
}
