package com.example.mockplatform.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record HttpRuleRequest(
        @NotBlank @Size(max = 128) String name,
        @NotBlank @Size(max = 512) String path,
        @NotBlank @Size(max = 16) String method,
        Map<String, String> matchHeaders,
        Map<String, String> matchQuery,
        @Size(max = 16) String bodyMatchType,
        @Size(max = 1048576) String bodyMatchValue,
        @Min(100) @Max(599) Integer statusCode,
        @Size(max = 128) String contentType,
        String responseBody,
        Map<String, List<String>> responseHeaders,
        @Min(0) @Max(60000) Integer delayMs,
        Integer priority,
        Boolean enabled,
        Long environmentId,
        Instant expiresAt,
        /** Explicit "permanent" request; when false/absent a new rule defaults to 24h. */
        Boolean permanent,
        /** Single IP, CIDR or comma separated list; blank means any source address. */
        @Size(max = 1024) String sourceIps,
        /**
         * Downstream service intercepted for outbound HTTP calls, as {@code host} or
         * {@code host:port} (a leading {@code *.} wildcard is allowed). Blank/null means the rule
         * is only reachable through the platform's {@code /mock/**} entry.
         */
        @Size(max = 255) String targetHost
) {
}
