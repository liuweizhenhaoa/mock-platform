package com.example.mockplatform.dto;

import java.util.List;

/** Result of turning a recording into an HTTP rule. The rule is always created disabled. */
public record GenerateRuleResult(
        boolean created,
        boolean duplicate,
        Long ruleId,
        String ruleName,
        List<DuplicateRule> existingRules,
        String message) {

    public record DuplicateRule(Long id, String name, boolean enabled, String method,
                                String path, String targetHost) {
    }
}
