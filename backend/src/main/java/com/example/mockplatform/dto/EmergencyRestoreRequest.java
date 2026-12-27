package com.example.mockplatform.dto;

import java.util.List;

/**
 * Optional body for the emergency-restore endpoint. Stops recorded before rule-id tracking existed
 * carry no exact membership, so the console confirms the rules to re-enable explicitly against the
 * inferred candidate list instead of restoring a recorded batch. Omitting the body keeps the
 * recorded-batch behaviour untouched.
 */
public record EmergencyRestoreRequest(List<Long> httpRuleIds, List<Long> methodRuleIds) {
}
