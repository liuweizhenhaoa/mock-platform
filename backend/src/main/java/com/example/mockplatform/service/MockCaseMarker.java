package com.example.mockplatform.service;

import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * The one place that answers "which Case does this rule answer to".
 *
 * <p>A Case is an ordinary HTTP rule keyed on the SDK's internal marker header, so this question is
 * asked in three places: when the platform echoes {@code X-Mock-Case} on a hit, when the workbench
 * decides whether a request's marker was actually claimed, and in tests that assert the two agree.
 * Keeping it in one static helper is what stops the runtime answer and the console's reading of it
 * from drifting apart.</p>
 */
public final class MockCaseMarker {

    private MockCaseMarker() {
    }

    /**
     * The Case name this rule is keyed on, i.e. the value it demands in {@code X-Mock-Case}. Null means
     * the rule is not a hand-switchable Case: it is the interface's default answer, it is selected by
     * business fields, or it only requires the header to exist. A wildcard/existence condition is
     * deliberately not a Case name either — advertising {@code *} would promise a marker nobody sends.
     */
    public static String caseNameOf(HttpMockRule rule, JsonSupport jsonSupport) {
        if (rule == null) {
            return null;
        }
        try {
            for (Map.Entry<String, String> entry
                    : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
                if (MockClientConfigService.CASE_HEADER.equalsIgnoreCase(entry.getKey())
                        && isCaseValue(entry.getValue())) {
                    return entry.getValue().trim();
                }
            }
        } catch (IllegalArgumentException e) {
            return null;
        }
        List<MatchCondition> conditions = storedMatchConditions(rule, jsonSupport);
        if (conditions == null) {
            return null;
        }
        for (MatchCondition condition : conditions) {
            if (!"header".equalsIgnoreCase(condition.source())
                    || !MockClientConfigService.CASE_HEADER.equalsIgnoreCase(condition.field())) {
                continue;
            }
            if (condition.operator() != null && !"equals".equalsIgnoreCase(condition.operator())) {
                continue;
            }
            JsonNode value = condition.value();
            if (value != null && value.isTextual() && isCaseValue(value.asText())) {
                return value.asText().trim();
            }
        }
        return null;
    }

    /**
     * Whether a request that carried {@code requestedCase} was answered by the rule that owns that Case.
     * Null means nobody asked for a Case; false is the case the console has to say out loud — the caller
     * asked for a Case and got somebody else's response, usually the interface's fallback.
     */
    public static Boolean claimedBy(String answeredCase, String requestedCase) {
        if (requestedCase == null || requestedCase.isBlank()) {
            return null;
        }
        String owner = answeredCase == null ? "" : answeredCase.trim();
        return !owner.isEmpty() && owner.equalsIgnoreCase(requestedCase.trim());
    }

    private static boolean isCaseValue(String value) {
        return value != null && !value.isBlank() && !"*".equals(value.trim());
    }

    /** Null means the stored JSON cannot be parsed; an empty list means no conditions. */
    private static List<MatchCondition> storedMatchConditions(HttpMockRule rule, JsonSupport jsonSupport) {
        String json = rule.getMatchConditions();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<MatchCondition> conditions = jsonSupport.readList(json, MatchCondition.class);
            return conditions == null ? List.of() : conditions;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
