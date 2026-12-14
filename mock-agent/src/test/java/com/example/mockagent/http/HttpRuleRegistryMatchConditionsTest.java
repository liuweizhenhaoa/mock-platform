package com.example.mockagent.http;

import com.example.mockagent.HttpTestSupport;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The agent must agree with the platform when deciding whether to rewrite a request. */
class HttpRuleRegistryMatchConditionsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    @AfterEach
    void reset() {
        HttpRuleRegistry.clear();
        com.example.mockagent.MockGate.resetForTests();
    }

    private AgentHttpRule.MatchCondition condition(String source, String field, String operator,
                                                   String valueJson) {
        AgentHttpRule.MatchCondition condition = new AgentHttpRule.MatchCondition();
        condition.setSource(source);
        condition.setField(field);
        condition.setOperator(operator);
        try {
            condition.setValue(valueJson == null ? null : mapper.readTree(valueJson));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
        return condition;
    }

    private AgentHttpRule rule(long id, String name, List<AgentHttpRule.MatchCondition> conditions) {
        AgentHttpRule rule = HttpTestSupport.rule("api.example.com", "/pay", "POST",
                Map.of(), Map.of(), "NONE", null);
        rule.setRuleId(id);
        rule.setName(name);
        rule.setMatchConditions(conditions);
        return rule;
    }

    @Test
    void headerQueryAndBodyConditionsSelectTheirOwnRule() {
        AgentHttpRule blue = rule(1L, "blue",
                List.of(condition("HEADER", "X-Channel", "equals", "\"blue\"")));
        AgentHttpRule pay = rule(2L, "pay",
                List.of(condition("QUERY", "scene", "regex", "\"^pay_\\\\d+$\"")));
        AgentHttpRule large = rule(3L, "large",
                List.of(condition("BODY", "$.order.amount", "equals", "1000")));
        HttpRuleRegistry.setRules(List.of(blue, pay, large));
        URI uri = URI.create("https://api.example.com/pay");

        assertThat(HttpRuleRegistry.match("POST", uri,
                Map.of("x-channel", List.of("BLUE")), null)).isSameAs(blue);
        assertThat(HttpRuleRegistry.match("POST", URI.create("https://api.example.com/pay?scene=pay_42"),
                Map.of(), null)).isSameAs(pay);
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(),
                "{\"order\":{\"amount\":\"1000.00\"}}".getBytes(StandardCharsets.UTF_8)))
                .isSameAs(large);
        assertThat(HttpRuleRegistry.match("POST", URI.create("https://api.example.com/pay?scene=refund"),
                Map.of(), "{\"order\":{\"amount\":500}}".getBytes(StandardCharsets.UTF_8)))
                .isNull();
    }

    @Test
    void missingOrInvalidBodyNeverMatchesBodyConditions() {
        AgentHttpRule large = rule(1L, "large",
                List.of(condition("BODY", "$.order.amount", "equals", "1000")));
        HttpRuleRegistry.setRules(List.of(large));
        URI uri = URI.create("https://api.example.com/pay");

        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(), null)).isNull();
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of(),
                "amount=1000".getBytes(StandardCharsets.UTF_8))).isNull();
        assertThat(HttpRuleRegistry.needsBody("POST", uri, Map.of())).isTrue();
    }

    @Test
    void legacyRulesWithoutConditionsStillMatchAndHeaderConditionsSkipBodyParsing() {
        AgentHttpRule legacy = HttpTestSupport.rule("api.example.com", "/pay", "POST",
                Map.of("X-Channel", "vip"), Map.of(), "NONE", null);
        legacy.setRuleId(1L);
        AgentHttpRule headerOnly = rule(2L, "header-only",
                List.of(condition("HEADER", "X-Tenant", "equals", "\"acme\"")));
        HttpRuleRegistry.setRules(List.of(legacy, headerOnly));
        URI uri = URI.create("https://api.example.com/pay");

        assertThat(HttpRuleRegistry.match("POST", uri,
                Map.of("X-Channel", List.of("vip")), null)).isSameAs(legacy);
        assertThat(HttpRuleRegistry.match("POST", uri,
                Map.of("X-Tenant", List.of("ACME")), null)).isSameAs(headerOnly);
        assertThat(HttpRuleRegistry.match("POST", uri, Map.of("X-Tenant", List.of("other")), null))
                .isNull();
        assertThat(HttpRuleRegistry.needsBody("POST", uri, Map.of("X-Tenant", List.of("acme"))))
                .isFalse();
    }
}
