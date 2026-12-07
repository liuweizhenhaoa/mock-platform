package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record MqTopicRequest(
        @NotBlank @Size(max = 128) String name,
        @Size(max = 512) String description
) {
}
