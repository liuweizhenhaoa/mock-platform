package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Batch "改响应": overwrites status/body (and optional content type/headers/delay) for a set of
 * rules while leaving their matching conditions untouched.
 *
 * <p>{@code faultInjection} follows the same "absent means keep" convention as {@code delayMs}:
 * null leaves each rule's own 故障注入 untouched, {@code {"mode":"none"}} clears it for every target,
 * and {@code timeout} / {@code reset} applies the same fault to all of them.</p>
 */
public record BatchResponseRequest(
        List<Long> ruleIds,
        Integer statusCode,
        String contentType,
        String responseBody,
        Map<String, List<String>> responseHeaders,
        Integer delayMs,
        FaultInjection faultInjection,
        Boolean dryRun,
        String idempotencyKey
) {
}
