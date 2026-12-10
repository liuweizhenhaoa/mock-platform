package com.example.mockplatform.dto;

/**
 * Optional overrides for cloning a method rule. Missing values keep the source configuration,
 * except {@code enabled}: a clone stays disabled unless explicitly enabled. Method rules have
 * no name column, so a copy is identified by the same class#method signature plus its own id.
 */
public record MethodRuleCloneRequest(
        Boolean enabled,
        /** Optional target environment; omitted keeps the source environment. */
        Long environmentId
) {
}
