package com.example.mockplatform.dto;

import jakarta.validation.constraints.Size;

/**
 * Optional overrides for cloning an HTTP mock rule. Missing values keep the source
 * configuration, except {@code enabled}: a clone stays disabled unless explicitly enabled so a
 * duplicate copy never starts answering traffic by accident.
 */
public record HttpRuleCloneRequest(
        @Size(max = 128) String name,
        @Size(max = 512) String path,
        Boolean enabled,
        Long environmentId
) {

    /** Backwards-compatible constructor for callers that do not override the path. */
    public HttpRuleCloneRequest(String name, Boolean enabled, Long environmentId) {
        this(name, null, enabled, environmentId);
    }
}
