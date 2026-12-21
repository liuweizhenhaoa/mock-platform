package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Batch "改响应": overwrites status/body (and optional content type/headers/delay) for a set of
 * rules while leaving their matching conditions untouched.
 */
public record BatchResponseRequest(
        List<Long> ruleIds,
        Integer statusCode,
        String contentType,
        String responseBody,
        Map<String, List<String>> responseHeaders,
        Integer delayMs,
        Boolean dryRun,
        String idempotencyKey
) {
}
