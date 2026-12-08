package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Adds or updates a project member. OWNER is not assignable: ownership is transferred through
 * {@code projects.owner} and its canonical OWNER row.
 */
public record ProjectMemberRequest(
        @NotBlank
        @Size(max = 128)
        String username,
        @NotBlank
        @Size(max = 16)
        String role
) {
}
