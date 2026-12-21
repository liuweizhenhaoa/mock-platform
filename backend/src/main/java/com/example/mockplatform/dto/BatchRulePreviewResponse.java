package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/** Dry-run result for the batch Mock wizard. {@code rules} are full requests ready for /batch. */
public record BatchRulePreviewResponse(
        int count,
        Long environmentId,
        String environmentCode,
        List<HttpRuleRequest> rules,
        List<Map<String, Object>> conflicts,
        List<Map<String, Object>> overlaps,
        List<String> warnings
) {
}
