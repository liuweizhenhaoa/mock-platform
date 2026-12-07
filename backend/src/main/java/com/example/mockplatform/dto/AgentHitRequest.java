package com.example.mockplatform.dto;

public record AgentHitRequest(
        String projectCode,
        String className,
        String methodName,
        String args,
        Long ruleId,
        String returned
) {
}
