package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record ProjectRequest(
        @NotBlank
        @Size(max = 64)
        @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '_' or '-'")
        String code,
        @NotBlank
        @Size(max = 128)
        String name,
        @Size(max = 512)
        String description
) {
}
