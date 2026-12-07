package com.example.mockplatform.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.Map;

public record HttpRuleRequest(
        @NotBlank @Size(max = 128) String name,
        @NotBlank @Size(max = 512) String path,
        @NotBlank @Size(max = 16) String method,
        Map<String, String> matchHeaders,
        Map<String, String> matchQuery,
        @Min(100) @Max(599) Integer statusCode,
        @Size(max = 128) String contentType,
        String responseBody,
        @Min(0) @Max(60000) Integer delayMs,
        Integer priority,
        Boolean enabled,
        Long environmentId
) {
}
