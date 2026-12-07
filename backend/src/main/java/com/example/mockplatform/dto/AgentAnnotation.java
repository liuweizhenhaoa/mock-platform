package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

public record AgentAnnotation(
        @NotBlank @Size(max = 512) String className,
        @NotBlank @Size(max = 256) String methodName,
        @Size(max = 1536) String signature,
        @Size(max = 64) List<@Size(max = 512) String> paramTypes,
        @Size(max = 512) String returnType,
        @Size(max = 200_000) String returnJson
) {
}
