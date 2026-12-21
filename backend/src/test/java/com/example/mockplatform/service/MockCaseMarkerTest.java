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

    @Test
    void claimsOnlyWhenTheAnsweringRuleOwnsTheAskedCase() {
        assertThat(MockCaseMarker.claimedBy("declined", "declined")).isTrue();
        // Names are compared the way the matcher compares them: case-insensitively, padding ignored.
        assertThat(MockCaseMarker.claimedBy(" Declined ", "DECLINED")).isTrue();
        // The fallback answered a request that asked for a Case: the console must be able to say this.
        assertThat(MockCaseMarker.claimedBy(null, "nope-xyz")).isFalse();
        assertThat(MockCaseMarker.claimedBy("", "nope-xyz")).isFalse();
        assertThat(MockCaseMarker.claimedBy("risk-hold", "declined")).isFalse();
        // Nobody asked for a Case, so there is no verdict to show.
        assertThat(MockCaseMarker.claimedBy("declined", null)).isNull();
        assertThat(MockCaseMarker.claimedBy("declined", "  ")).isNull();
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
