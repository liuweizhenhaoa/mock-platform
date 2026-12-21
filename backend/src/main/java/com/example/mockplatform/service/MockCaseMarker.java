package com.example.mockplatform.service;

import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The one place that answers "which Case does this rule answer to".
 *
 * <p>A Case is an ordinary HTTP rule keyed on the SDK's internal marker header, so this question is
 * asked in four places: when the platform echoes {@code X-Mock-Case} on a hit, when the workbench decides
 * whether a request's marker was actually claimed, when the config payload decides which Cases the debug
 * panel may click, and in tests that assert those agree. The claim verdict asks a fifth question that only
 * the rule can answer — how <em>this</em> rule reads its own marker value — because the legacy header
 * matcher accepts a case-insensitive substring while a structured {@code equals} does not. Keeping the
 * reading and its comparison here is what stops the runtime answer, the console's reading of it and the
 * SDK's catalogue from drifting apart.</p>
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
     * Whether the rule that answered really took the Case the caller asked for.
     *
     * <p>"Took it" is the matcher's own test, not a name comparison: a legacy {@code matchHeaders} rule
     * accepts any marker that <em>contains</em> its value, so {@code X-Mock-Case: my-declined-2} hitting the
     * rule marked {@code declined} is a claimed Case even though the two strings differ. A structured
     * {@code equals} condition stays strict. A rule that names no Case — the interface's fallback, one
     * selected by business fields, or one that only requires the header to exist — claims nothing, which is
     * the verdict the console has to say out loud. Null means nobody asked for a Case or nothing answered.</p>
     */
    public static Boolean claimedBy(HttpMockRule answerer, String requestedCase, JsonSupport jsonSupport) {
        if (requestedCase == null || requestedCase.isBlank() || answerer == null) {
            return null;
        }
        String owner = caseNameOf(answerer, jsonSupport);
        if (owner == null) {
            return false;
        }
        for (MarkerReading reading : markerReadings(answerer, jsonSupport)) {
            if (owner.equalsIgnoreCase(reading.value() == null ? "" : reading.value().trim())
                    && accepts(reading, requestedCase)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The marker test one reading puts on a request value, read straight off the matcher: legacy values and
     * {@code contains} conditions match case-insensitive substrings, {@code equals} compares whole values
     * ignoring case, {@code regex} uses {@link MatchConditionMatcher#regexFind} like the hit path does, and
     * a bare existence read accepts whatever was sent. This restates what already decided the hit; it does
     * not change matching, and it is the only place the console and the SDK may take the rule from.
     */
    public static boolean accepts(MarkerReading reading, String requestedCase) {
        if (reading == null || requestedCase == null || requestedCase.isBlank()) {
            return false;
        }
        String asked = requestedCase.trim();
        String wanted = reading.value() == null ? "" : reading.value().trim();
        String operator = reading.operator() == null || reading.operator().isBlank()
                ? "equals" : reading.operator().trim().toLowerCase(Locale.ROOT);
        if ("exists".equals(operator)) {
            return true;
        }
        if (wanted.isEmpty()) {
            return false;
        }
        return switch (operator) {
            case "contains" -> containsIgnoreCase(asked, wanted);
            case "regex" -> MatchConditionMatcher.regexFind(asked, wanted);
            case "notexists" -> false;
            default -> wanted.equalsIgnoreCase(asked);
        };
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static boolean isCaseValue(String value) {
        return value != null && !value.isBlank() && !"*".equals(value.trim());
    }

    /**
     * One condition the rule puts on the marker header, for display: {@code operator} is how the platform
     * will actually read it ({@code exists} for the legacy wildcard, otherwise equals / contains / regex as
     * stored) and {@code value} is the stored text. Readings are never Case names.
     */
    public record MarkerReading(String operator, String value) {
    }

    /**
     * Every condition this rule makes on {@code X-Mock-Case}, in stored order, including the ones that do
     * not name a Case. The config payload needs them so a "matches any marker" rule can be described as
     * what it is instead of being reported as the interface's unconditional default.
     *
     * <p>Unparseable stored JSON degrades to the readings that could be read, never to an exception: this
     * runs inside a readable endpoint that must answer for every rule.</p>
     */
    public static List<MarkerReading> markerReadings(HttpMockRule rule, JsonSupport jsonSupport) {
        if (rule == null) {
            return List.of();
        }
        List<MarkerReading> readings = new ArrayList<>();
        try {
            for (Map.Entry<String, String> entry
                    : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
                if (!MockClientConfigService.CASE_HEADER.equalsIgnoreCase(entry.getKey())) {
                    continue;
                }
                String value = entry.getValue() == null ? "" : entry.getValue().trim();
                readings.add(new MarkerReading("*".equals(value) ? "exists" : "contains", value));
            }
        } catch (IllegalArgumentException ignored) {
            // stored matchHeaders are normalized on save; a broken value just adds no reading
        }
        List<MatchCondition> conditions = storedMatchConditions(rule, jsonSupport);
        if (conditions == null) {
            return List.copyOf(readings);
        }
        for (MatchCondition condition : conditions) {
            if (!"header".equalsIgnoreCase(condition.source())
                    || !MockClientConfigService.CASE_HEADER.equalsIgnoreCase(condition.field())) {
                continue;
            }
            String operator = condition.operator() == null || condition.operator().isBlank()
                    ? "equals" : condition.operator().trim().toLowerCase(Locale.ROOT);
            JsonNode value = condition.value();
            String text = value == null || value.isNull() ? ""
                    : value.isTextual() ? value.asText().trim() : value.toString();
            readings.add(new MarkerReading(operator, text));
        }
        return List.copyOf(readings);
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
