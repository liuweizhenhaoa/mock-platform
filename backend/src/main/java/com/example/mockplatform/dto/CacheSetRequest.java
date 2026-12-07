package com.example.mockplatform.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record CacheSetRequest(
        @NotBlank @Size(max = 512) String key,
        @NotNull String value,
        @Min(0) Integer ttlSeconds
) {
}
