package com.example.mockplatform.dto;

/**
 * Report sent by the java agent for both hits and throttled misses.
 * Older agents only send the first six fields; {@code matched} then defaults to {@code ruleId != null}.
 */
public record AgentHitRequest(
        String projectCode,
        String className,
        String methodName,
        String args,
        Long ruleId,
        String returned,
        String ruleName,
        Boolean matched,
        String missReason,
        Long durationMs,
        String environment
) {
}
