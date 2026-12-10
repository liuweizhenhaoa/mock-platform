package com.example.mockplatform.dto;

import com.example.mockplatform.common.json.LenientStringMapDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.NotBlank;

import java.util.Map;

public record PublishRequest(
        @NotBlank String content,
        @JsonDeserialize(using = LenientStringMapDeserializer.class)
        Map<String, String> headers
) {
}
