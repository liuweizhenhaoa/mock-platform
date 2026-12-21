package com.example.mockplatform.dto;

import java.util.List;

/**
 * Batch "加条件": new conditions are ANDed with each rule's existing conditions, which are kept
 * untouched. {@code dryRun} returns affected count and shadow warnings without writing.
 */
public record BatchConditionsRequest(
        List<Long> ruleIds,
        List<MatchCondition> conditions,
        Boolean dryRun,
        String idempotencyKey
) {
}
