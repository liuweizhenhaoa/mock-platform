package com.example.mockplatform.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Optional overrides for cloning an environment. The copy is never the default and never
 * production, even when the source is, so a clone cannot silently reject mock rules.
 */
public record EnvironmentCloneRequest(
        @Size(max = 64)
        @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '_' or '-'")
        String code,
        @Size(max = 128) String name,
        /** Null means copy the environment's HTTP rules, matching the one-click UI default. */
        Boolean includeRules
) {
}
