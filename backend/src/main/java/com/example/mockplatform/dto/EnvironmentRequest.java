package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Create payload. {@code code} is immutable afterwards; use {@link EnvironmentUpdateRequest}
 * to change the display name or description.
 */
public record EnvironmentRequest(
        @NotBlank
        @Size(max = 64)
        @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '_' or '-'")
        String code,
        @NotBlank
        @Size(max = 128)
        String name,
        @Size(max = 512)
        String description,
        /**
         * Production environments reject all mock rules. Null derives the value from the code
         * ({@code prod}/{@code production}), keeping old clients and data compatible.
         */
        Boolean production
) {
}
