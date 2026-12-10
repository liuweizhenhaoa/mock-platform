package com.example.mockplatform.dto;

import jakarta.validation.constraints.Size;

/**
 * Optional overrides for cloning an MQ rule. Missing values keep the source configuration,
 * except {@code enabled}: a clone stays disabled unless explicitly enabled so a duplicate copy
 * never starts answering messages by accident.
 */
public record MqRuleCloneRequest(
        @Size(max = 128) String name,
        Boolean enabled,
        /** Optional target environment; omitted keeps the source environment. */
        Long environmentId
) {
}
