package com.example.mockplatform.dto;

public record AgentRule(
        Long ruleId,
        String className,
        String methodName,
        String argMatchType,
        String argMatchValue,
        String returnJson
) {
}
