package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.Map;

public record PublishRequest(
        @NotBlank String content,
        Map<String, String> headers
) {
}
