package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Matching semantics must mirror the platform, because the agent decides locally. */
class HttpRuleRegistryTest {

    @BeforeEach
    @AfterEach
    void reset() {
        HttpRuleRegistry.clear();
        com.example.mockagent.MockGate.resetForTests();
    }

    @Test
    void matchesExactPathWildcardsAndBraces() {
        URI uri = URI.create("https://api.example.com/v1/users/42/orders");
        assertThat(HttpRuleRegistry.pathMatches("/v1/users/42/orders", uri.getPath())).isTrue();
        assertThat(HttpRuleRegistry.pathMatches("/v1/users/*/orders", uri.getPath())).isTrue();
        assertThat(HttpRuleRegistry.pathMatches("/v1/users/{id}/orders", uri.getPath())).isTrue();
        assertThat(HttpRuleRegistry.pathMatches("/v1/**", uri.getPath())).isTrue();
        assertThat(HttpRuleRegistry.pathMatches("/v1/users/*", uri.getPath())).isFalse();
        assertThat(HttpRuleRegistry.pathMatches("/v2/**", uri.getPath())).isFalse();
    }

    @Test
    void hostMatchHonoursPortAndWildcardSuffix() {
        assertThat(HttpRuleRegistry.hostMatches("api.example.com",
                URI.create("https://api.example.com/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("api.example.com:443",
                URI.create("https://api.example.com/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("api.example.com:8443",
                URI.create("https://api.example.com/x"))).isFalse();
        assertThat(HttpRuleRegistry.hostMatches("*.example.com",
                URI.create("https://pay.example.com/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("*.example.com",
                URI.create("https://example.com/x"))).isFalse();
        assertThat(HttpRuleRegistry.hostMatches("*.example.com:8443",
                URI.create("https://pay.example.com:8443/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("*.example.com:8443",
                URI.create("https://pay.example.com/x"))).isFalse();
        assertThat(HttpRuleRegistry.hostMatches("*.example.com",
                URI.create("https://pay.example.com:8443/x"))).isTrue();
    }

    @Test
    void hostMatchSupportsBracketedIpv6LiteralsAndPorts() {
        assertThat(HttpRuleRegistry.hostMatches("[::1]",
                URI.create("http://[::1]:8080/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("[::1]:8080",
                URI.create("http://[::1]:8080/x"))).isTrue();
        assertThat(HttpRuleRegistry.hostMatches("[::1]:8080",
                URI.create("http://[::1]:9090/x"))).isFalse();
        assertThat(HttpRuleRegistry.hostMatches("[::1]",
                URI.create("http://[::2]/x"))).isFalse();
        assertThat(HttpRuleRegistry.hostMatches("[2001:db8::1]:443",
                URI.create("https://[2001:db8::1]/x"))).isTrue();
    }

    @Test
    void headerMatchingIsCaseInsensitiveContains() {
        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/**", "GET",
                Map.of("X-Tenant", "ACME"), Map.of(), "NONE", null)));
        URI uri = URI.create("https://api.example.com/orders");

        assertThat(HttpRuleRegistry.match("GET", uri,
                Map.of("x-tenant", List.of("acme-eu")), null)).isNotNull();
        assertThat(HttpRuleRegistry.match("GET", uri,
                Map.of("X-Tenant", List.of("other")), null)).isNull();
        assertThat(HttpRuleRegistry.match("GET", uri, Map.of(), null)).isNull();
    }

    @Test
    void headerStarOnlyRequiresPresence() {
        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/**", "POST",
                Map.of("X-Trace", "*"), Map.of(), "NONE", null)));
        URI uri = URI.create("https://api.example.com/orders");

        assertThat(HttpRuleRegistry.match("POST", uri, Map.of("X-Trace", List.of("x")), null))
                .isNotNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), null)).isNull();
    }

    @Test
    void queryMatchingIsCaseInsensitiveAndSupportsStar() {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("tenant", "ACME");
        query.put("page", "*");
        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/search", "GET",
                Map.of(), query, "NONE", null)));
        URI uri = URI.create("https://api.example.com/search?tenant=acme&page=2");

        assertThat(HttpRuleRegistry.match("GET", uri, Map.of(), null)).isNotNull();
        assertThat(HttpRuleRegistry.match("GET",
                URI.create("https://api.example.com/search?tenant=other&page=2"), Map.of(), null))
                .isNull();
        assertThat(HttpRuleRegistry.match("GET",
                URI.create("https://api.example.com/search?tenant=acme"), Map.of(), null)).isNull();
    }

    @Test
    void bodyRulesMatchExactContainsAndJsonSubset() {
        URI uri = URI.create("https://api.example.com/orders");
        byte[] body = "{\"amount\":10,\"customer\":\"acme\"}"
                .getBytes(StandardCharsets.UTF_8);

        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/orders", "POST",
                Map.of(), Map.of(), "EXACT",
                "{\"amount\":10,\"customer\":\"acme\"}")));
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), body)).isNotNull();

        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/orders", "POST",
                Map.of(), Map.of(), "CONTAINS", "acme")));
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), body)).isNotNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), null)).isNull();

        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/orders", "POST",
                Map.of(), Map.of(), "JSON", "{\"amount\":10}")));
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), body)).isNotNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(),
                "{\"amount\":11}".getBytes(StandardCharsets.UTF_8))).isNull();
    }

    @Test
    void needsBodyOnlyWhenABodyRuleCouldMatch() {
        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/**", "POST",
                Map.of(), Map.of(), "NONE", null)));
        URI uri = URI.create("https://api.example.com/orders");
        assertThat(HttpRuleRegistry.needsBody("POST", uri, Map.of())).isFalse();

        HttpRuleRegistry.setRules(List.of(HttpTestSupport.rule("api.example.com", "/orders", "POST",
                Map.of(), Map.of(), "CONTAINS", "x")));
        assertThat(HttpRuleRegistry.needsBody("POST", uri, Map.of())).isTrue();
        assertThat(HttpRuleRegistry.needsBody("GET", uri, Map.of())).isFalse();
    }

    @Test
    void specificityPrefersPriorityThenBodyThenLiteralSegments() {
        AgentHttpRule catchAll = HttpTestSupport.rule("api.example.com", "/**", "ANY");
        catchAll.setRuleId(1L);
        catchAll.setPriority(0);

        AgentHttpRule bodyRule = HttpTestSupport.rule("api.example.com", "/**", "ANY",
                Map.of(), Map.of(), "CONTAINS", "needle");
        bodyRule.setRuleId(2L);

        AgentHttpRule literalRule = HttpTestSupport.rule("api.example.com", "/v1/orders", "POST");
        literalRule.setRuleId(3L);

        AgentHttpRule topPriority = HttpTestSupport.rule("api.example.com", "/v1/**", "POST");
        topPriority.setRuleId(4L);
        topPriority.setPriority(9);

        // Deliberately unsorted: setRules must order by the platform specificity rules.
        HttpRuleRegistry.setRules(List.of(catchAll, bodyRule, literalRule, topPriority));

        URI uri = URI.create("https://api.example.com/v1/orders");
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), null).getRuleId()).isEqualTo(4L);
    }

    @Test
    void matchBodySelectsRulesByAmountAndRequiresTheBody() throws Exception {
        AgentHttpRule small = matchBodyRule("api.example.com", "/pay", 1L,
                "amount", "equals", "100");
        AgentHttpRule large = matchBodyRule("api.example.com", "/pay", 2L,
                "amount", "gte", "1000");
        HttpRuleRegistry.setRules(List.of(small, large));

        URI uri = URI.create("https://api.example.com/pay");
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), json("{\"amount\":100}")).getRuleId())
                .isEqualTo(1L);
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), json("{\"amount\":\"1000.00\"}")).getRuleId())
                .isEqualTo(2L);
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), json("{\"amount\":500}"))).isNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), null)).isNull();
        assertThat(HttpRuleRegistry.needsBody("POST", uri, Map.of())).isTrue();
    }

    @Test
    void matchBodyReadsNestedPathsAndCombinesWithHeaders() throws Exception {
        AgentHttpRule rule = matchBodyRule("api.example.com", "/pay", 1L,
                "order.amount", "gte", "100");
        rule.setMatchHeaders(Map.of("X-Channel", "vip"));
        HttpRuleRegistry.setRules(List.of(rule));

        URI uri = URI.create("https://api.example.com/pay");
        byte[] body = json("{\"order\":{\"amount\":\"100.00\"}}");
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of("X-Channel", List.of("vip")), body))
                .isNotNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of("X-Channel", List.of("web")), body)).isNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of("X-Channel", List.of("vip")),
                json("{\"order\":{\"amount\":99}}"))).isNull();
    }

    @Test
    void rulesWithoutTargetHostAreDropped() {
        AgentHttpRule noTarget = HttpTestSupport.rule(null, "/**", "GET");
        AgentHttpRule withTarget = HttpTestSupport.rule("api.example.com", "/**", "GET");
        HttpRuleRegistry.setRules(List.of(noTarget, withTarget));

        assertThat(HttpRuleRegistry.getRules()).containsExactly(withTarget);
        assertThat(HttpRuleRegistry.hasTarget("GET", URI.create("https://api.example.com/x")))
                .isTrue();
    }

    private static byte[] json(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static AgentHttpRule matchBodyRule(String host, String path, long ruleId,
                                               String field, String operator, String valueJson)
            throws Exception {
        AgentHttpRule rule = HttpTestSupport.rule(host, path, "POST");
        rule.setRuleId(ruleId);
        AgentHttpRule.BodyCondition condition = new AgentHttpRule.BodyCondition();
        condition.setPath(field);
        condition.setOperator(operator);
        condition.setValue(new com.fasterxml.jackson.databind.ObjectMapper().readTree(valueJson));
        rule.setMatchBody(List.of(condition));
        return rule;
    }

    @Test
    void productionVerdictClearsCachedRulesAndBlocksTheGate() {
        HttpRuleRegistry.setRules(List.of(
                HttpTestSupport.rule("api.example.com", "/**", "GET")));
        HttpRuleRegistry.apply(new HttpRuleRegistry.FetchResult(List.of(), false,
                "PRODUCTION_ENVIRONMENT", true));

        assertThat(HttpRuleRegistry.getRules()).isEmpty();
        assertThat(com.example.mockagent.MockGate.isAllowed()).isFalse();
        assertThat(com.example.mockagent.MockGate.reason()).isEqualTo("PRODUCTION_ENVIRONMENT");
    }
}
