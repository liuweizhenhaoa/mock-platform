package com.example.mockplatform.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public record MqRuleRequest(
        @NotBlank @Size(max = 128) String name,
        @NotBlank @Pattern(regexp = "ANY|CONTAINS|REGEX") String matchType,
        @Size(max = 1024) String matchValue,
        @NotBlank String replyBody,
        @Min(0) Integer delayMs,
        Boolean enabled,
        Instant expiresAt,
        Boolean permanent,
        /** Optional; omitted selects the project default (updates keep the current one). */
        Long environmentId
) {
}
