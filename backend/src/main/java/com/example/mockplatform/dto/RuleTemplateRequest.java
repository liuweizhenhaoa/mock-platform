package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Template payload is the JSON text shown in the editor, kept as an opaque string so the
 * backend does not have to mirror every rule field.
 */
public record RuleTemplateRequest(
        @NotBlank @Size(max = 128) String name,
        @NotBlank @Pattern(regexp = "HTTP|METHOD") String resourceType,
        @NotBlank @Size(max = 200_000) String payload
) {
}
