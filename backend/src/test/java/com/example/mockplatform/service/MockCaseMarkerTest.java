package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one reading of "which Case does this rule answer to". The runtime's {@code X-Mock-Case} echo, the
 * console's hit evidence and the SDK's Case catalogue all go through here, so this is where they are kept
 * honest: a rule that merely requires the header, a rule keyed on business fields, and a rule whose stored
 * JSON is broken all have to answer "no Case" rather than advertise a name nobody can select.
 */
class MockCaseMarkerTest {

    private final JsonSupport jsonSupport = new JsonSupport(new ObjectMapper());

    @Test
    void readsTheCaseFromTheLegacyHeaderMatcher() {
        assertThat(MockCaseMarker.caseNameOf(rule(null, "{\"X-Mock-Case\":\"declined\"}"), jsonSupport))
                .isEqualTo("declined");
        // Header names are matched case-insensitively, and the stored value may be padded.
        assertThat(MockCaseMarker.caseNameOf(rule(null, "{\"x-mock-case\":\"  risk-hold \"}"), jsonSupport))
                .isEqualTo("risk-hold");
    }

    @Test
    void readsTheCaseFromAnExplicitEqualsCondition() {
        assertThat(MockCaseMarker.caseNameOf(rule(
                "[{\"source\":\"HEADER\",\"field\":\"X-Mock-Case\",\"operator\":\"equals\",\"value\":\"timeout\"}]",
                null), jsonSupport)).isEqualTo("timeout");
        // An omitted operator means equals, the same default the matcher applies.
        assertThat(MockCaseMarker.caseNameOf(rule(
                "[{\"source\":\"header\",\"field\":\"x-mock-case\",\"value\":\"timeout\"}]", null), jsonSupport))
                .isEqualTo("timeout");
    }

    @Test
    void aRuleThatOnlyRequiresTheHeaderHasNoNameToShow() {
        // "*" is a selector, not a Case: advertising it would promise a marker the SDK never sends.
        assertThat(MockCaseMarker.caseNameOf(rule(null, "{\"X-Mock-Case\":\"*\"}"), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(rule(null, "{\"X-Mock-Case\":\"\"}"), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"exists\"}]", null), jsonSupport))
                .isNull();
        assertThat(MockCaseMarker.caseNameOf(rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"contains\",\"value\":\"del\"}]",
                null), jsonSupport)).isNull();
    }

    @Test
    void businessConditionsAndBrokenJsonAnswerNoCase() {
        assertThat(MockCaseMarker.caseNameOf(rule(
                "[{\"source\":\"BODY\",\"field\":\"$.tenant\",\"operator\":\"equals\",\"value\":\"acme\"}]",
                "{\"tenant\":\"acme\"}"), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(rule("{not json", null), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(rule(null, "{not json"), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(rule(null, null), jsonSupport)).isNull();
        assertThat(MockCaseMarker.caseNameOf(null, jsonSupport)).isNull();
    }

    /**
     * Claiming is the answering rule's own marker test, not a comparison of two names. Legacy values are
     * case-insensitive substrings (that is what let the request through), so a marker that merely contains
     * the rule's value was taken by that rule; a structured {@code equals} stays strict.
     */
    @Test
    void claimsFollowTheMarkerTestTheAnsweringRulePutOnTheRequest() {
        HttpMockRule legacy = rule(null, "{\"X-Mock-Case\":\"declined\"}");
        assertThat(MockCaseMarker.claimedBy(legacy, "declined", jsonSupport)).isTrue();
        assertThat(MockCaseMarker.claimedBy(legacy, "DECLINED", jsonSupport)).isTrue();
        assertThat(MockCaseMarker.claimedBy(legacy, "my-declined-2", jsonSupport)).isTrue();
        assertThat(MockCaseMarker.claimedBy(legacy, "MY-DECLINED-2", jsonSupport)).isTrue();
        // A marker that only shares a prefix is not a substring of the rule's value, so the rule never saw it.
        assertThat(MockCaseMarker.claimedBy(legacy, "my-decl-2", jsonSupport)).isFalse();
        // Padding on the stored value is trimmed, exactly like the echoed Case name is.
        assertThat(MockCaseMarker.claimedBy(rule(null, "{\"x-mock-case\":\" risk-hold \"}"),
                "x-risk-hold", jsonSupport)).isTrue();
        // A different Case's name is not a substring of this one, so the asked Case went unanswered.
        assertThat(MockCaseMarker.claimedBy(rule(null, "{\"X-Mock-Case\":\"risk-hold\"}"),
                "declined", jsonSupport)).isFalse();

        HttpMockRule strict = rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"equals\",\"value\":\"timeout\"}]",
                null);
        assertThat(MockCaseMarker.claimedBy(strict, "timeout", jsonSupport)).isTrue();
        assertThat(MockCaseMarker.claimedBy(strict, "TIMEOUT", jsonSupport)).isTrue();
        assertThat(MockCaseMarker.claimedBy(strict, "my-timeout-2", jsonSupport)).isFalse();

        // The interface's default answer, or a rule picked by business fields, claims nobody's Case.
        assertThat(MockCaseMarker.claimedBy(rule(null, null), "nope-xyz", jsonSupport)).isFalse();
        assertThat(MockCaseMarker.claimedBy(rule(
                "[{\"source\":\"query\",\"field\":\"tenant\",\"operator\":\"equals\",\"value\":\"acme\"}]",
                null), "nope-xyz", jsonSupport)).isFalse();
        // An existence read is not a named Case, however the marker is spelled — same verdict as the echo.
        assertThat(MockCaseMarker.claimedBy(rule(null, "{\"X-Mock-Case\":\"*\"}"), "whatever", jsonSupport))
                .isFalse();
        assertThat(MockCaseMarker.claimedBy(rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"exists\"}]", null),
                "whatever", jsonSupport)).isFalse();

        // Nobody asked for a Case, or nothing answered: there is no verdict to show.
        assertThat(MockCaseMarker.claimedBy(legacy, null, jsonSupport)).isNull();
        assertThat(MockCaseMarker.claimedBy(legacy, "  ", jsonSupport)).isNull();
        assertThat(MockCaseMarker.claimedBy(null, "declined", jsonSupport)).isNull();
    }

    /** Each reading is accepted the way the hit path compares it, including the broken-pattern edge. */
    @Test
    void acceptsEachMarkerReadingTheWayTheMatcherDoes() {
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("contains", "decl"), "MY-DECL-2"))
                .isTrue();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("contains", "del"), "MY-DECL-2"))
                .isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("contains", "del"), "ready"))
                .isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("equals", " declined "), "DECLINED"))
                .isTrue();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("equals", "declined"), "declined-2"))
                .isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("regex", "^dec"), "declined"))
                .isTrue();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("regex", "^del"), "declined"))
                .isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("regex", "^z"), "declined"))
                .isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("regex", "["), "declined"))
                .isFalse();
        // An existence read accepts whatever was sent; its opposite accepts nothing that arrived.
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("exists", ""), "anything")).isTrue();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("notExists", ""), "anything"))
                .isFalse();
        // No value to judge, or a reading with no value to match against, is never a claim.
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("equals", "declined"), "  ")).isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("equals", "declined"), null)).isFalse();
        assertThat(MockCaseMarker.accepts(new MockCaseMarker.MarkerReading("equals", ""), "declined")).isFalse();
        assertThat(MockCaseMarker.accepts(null, "declined")).isFalse();
    }

    /**
     * The config payload lists these readings so a rule that reads the marker without naming a Case can
     * explain itself. The wildcard must not disappear into "no conditions", which the panel would then
     * report as the interface's unconditional default.
     */
    @Test
    void listsEveryMarkerConditionEvenTheOnesThatNameNoCase() {
        assertThat(MockCaseMarker.markerReadings(rule(null, "{\"X-Mock-Case\":\"*\"}"), jsonSupport))
                .containsExactly(new MockCaseMarker.MarkerReading("exists", "*"));
        assertThat(MockCaseMarker.markerReadings(rule(null, "{\"x-mock-case\":\" declined \"}"), jsonSupport))
                .containsExactly(new MockCaseMarker.MarkerReading("contains", "declined"));
        // The new-style matcher keeps its own operator; an omitted one is equals, like the matcher's default.
        assertThat(MockCaseMarker.markerReadings(rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"regex\",\"value\":\"^del\"}]",
                null), jsonSupport))
                .containsExactly(new MockCaseMarker.MarkerReading("regex", "^del"));
        assertThat(MockCaseMarker.markerReadings(rule(
                "[{\"source\":\"header\",\"field\":\"X-Mock-Case\",\"operator\":\"exists\"}]", null), jsonSupport))
                .containsExactly(new MockCaseMarker.MarkerReading("exists", ""));
        // Business fields are not marker readings, and broken stored JSON answers with no readings at all.
        assertThat(MockCaseMarker.markerReadings(rule(
                "[{\"source\":\"query\",\"field\":\"tenant\",\"operator\":\"equals\",\"value\":\"acme\"}]",
                null), jsonSupport)).isEmpty();
        assertThat(MockCaseMarker.markerReadings(rule("{not json", "{not json"), jsonSupport)).isEmpty();
        assertThat(MockCaseMarker.markerReadings(null, jsonSupport)).isEmpty();
    }

    /** Whatever the runtime can name a Case always came from a marker reading, so the two views agree. */
    @Test
    void aNamedCaseAlwaysComesFromAMarkerReading() {
        String[] stored = {
                "{\"X-Mock-Case\":\"declined\"}",
                "{\"X-Mock-Case\":\"*\"}",
                null
        };
        for (String matchHeaders : stored) {
            HttpMockRule rule = rule("[{\"source\":\"header\",\"field\":\"other\",\"operator\":\"exists\"}]",
                    matchHeaders);
            String name = MockCaseMarker.caseNameOf(rule, jsonSupport);
            if (name != null) {
                assertThat(MockCaseMarker.markerReadings(rule, jsonSupport))
                        .as("case name %s must come from a listed marker reading", name)
                        .anySatisfy(reading -> assertThat(reading.value()).isEqualTo(name));
            }
        }
    }

    private static HttpMockRule rule(String matchConditions, String matchHeaders) {
        HttpMockRule rule = new HttpMockRule();
        rule.setName("rule");
        rule.setMethod("POST");
        rule.setPath("/api/pay");
        rule.setMatchConditions(matchConditions);
        rule.setMatchHeaders(matchHeaders);
        return rule;
    }
}
