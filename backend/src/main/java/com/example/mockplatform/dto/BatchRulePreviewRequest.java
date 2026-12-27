package com.example.mockplatform.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Request for the batch Mock wizard preflight. It describes how candidate rules are generated
 * and is replayed against the same validation code as real writes, so preview and create agree.
 */
public record BatchRulePreviewRequest(
        Long environmentId,
        String method,
        String name,
        Range range,
        List<MatchCondition> conditions,
        ResponseSpec response,
        Integer priority,
        Boolean enabled,
        Instant expiresAt,
        Boolean permanent
) {

    public record Range(
            String type,
            String pathPrefix,
            List<InterfaceSpec> interfaces
    ) {
    }

    /**
     * One exact interface. Response overrides are optional: when absent the shared
     * {@link ResponseSpec} applies. The OpenAPI/recorded strategies fill them per interface.
     */
    public record InterfaceSpec(
            String method,
            String path,
            String name,
            Integer statusCode,
            String contentType,
            String responseBody,
            Map<String, List<String>> responseHeaders,
            Integer delayMs,
            String targetHost,
            /** Optional per-interface 故障注入 override; null falls back to the shared response spec. */
            FaultInjection faultInjection
    ) {
    }

    public record ResponseSpec(
            Integer statusCode,
            String contentType,
            String responseBody,
            Map<String, List<String>> responseHeaders,
            Integer delayMs,
            /** Fault applied to every generated rule; null / {@code none} answers normally. */
            FaultInjection faultInjection
    ) {
    }
}
