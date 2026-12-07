package com.example.mockplatform.dto;

import java.time.Instant;

public record CacheGetResponse(
        boolean found,
        String key,
        String value,
        Instant expireAt
) {
}
