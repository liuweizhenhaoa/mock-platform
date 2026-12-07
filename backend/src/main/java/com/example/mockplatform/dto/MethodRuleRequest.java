package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public record MethodRuleRequest(
        @NotBlank @Size(max = 512) String className,
        @NotBlank @Size(max = 256) String methodName,
        @NotBlank @Pattern(regexp = "NONE|EQUALS|CONTAINS|REGEX") String argMatchType,
        @Size(max = 1024) String argMatchValue,
        @NotBlank String returnJson,
        Integer priority,
        Boolean enabled,
        Long environmentId,
        Boolean confirmAnnotation,
        Instant expiresAt,
        Boolean permanent
) {
}
