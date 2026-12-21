package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The one reading of "which Case does this rule answer to". Both the runtime's {@code X-Mock-Case} echo
 * and the console's hit evidence go through here, so this is where the two are kept honest: a rule that
 * merely requires the header, a rule keyed on business fields, and a rule whose stored JSON is broken all
 * have to answer "no Case" rather than advertise a name nobody can select.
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
