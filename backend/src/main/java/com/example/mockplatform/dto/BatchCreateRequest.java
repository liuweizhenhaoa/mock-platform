package com.example.mockplatform.dto;

import java.util.List;

/** Atomic batch create payload. Prefer passing the rules returned by /batch/preview verbatim. */
public record BatchCreateRequest(
        List<HttpRuleRequest> rules,
        String idempotencyKey
) {
}
