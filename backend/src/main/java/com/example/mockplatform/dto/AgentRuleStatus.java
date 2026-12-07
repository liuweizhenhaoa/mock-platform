package com.example.mockplatform.dto;

/**
 * One rule validation result reported by an agent.
 *
 * <p>status is the agent-side code: LOADED / CLASS_NOT_FOUND / METHOD_NOT_FOUND /
 * ARG_TYPE_MISMATCH / VALIDATION_ERROR.</p>
 */
public record AgentRuleStatus(Long ruleId, String status, String message) {
}
