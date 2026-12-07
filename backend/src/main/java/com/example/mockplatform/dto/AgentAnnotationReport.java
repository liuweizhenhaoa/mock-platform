package com.example.mockplatform.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Startup annotation scan reported by a Java agent. It contains metadata only; source code is
 * never part of this contract.
 */
public record AgentAnnotationReport(
        @NotBlank @Size(max = 128) String projectCode,
        @NotBlank @Size(max = 128) String agentId,
        @Size(max = 128) String environment,
        @NotEmpty @Size(max = 5000) List<@Valid AgentAnnotation> annotations
) {
}
