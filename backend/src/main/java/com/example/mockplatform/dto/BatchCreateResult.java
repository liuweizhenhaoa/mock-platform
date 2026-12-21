package com.example.mockplatform.dto;

import com.example.mockplatform.entity.HttpMockRule;

import java.util.List;

/** Result of an atomic batch create. {@code replayed} is true when an idempotency key matched. */
public record BatchCreateResult(
        int count,
        List<HttpMockRule> created,
        boolean replayed
) {
}
