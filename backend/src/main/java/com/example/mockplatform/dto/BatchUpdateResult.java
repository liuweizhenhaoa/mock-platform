package com.example.mockplatform.dto;

import com.example.mockplatform.entity.HttpMockRule;

import java.util.List;
import java.util.Map;

/** Result of batch condition/response updates; dryRun leaves the database unchanged. */
public record BatchUpdateResult(
        int affected,
        List<HttpMockRule> rules,
        List<Map<String, Object>> shadowed,
        boolean dryRun,
        boolean mixedResponses,
        boolean replayed
) {
}
