package com.example.mockplatform.service;

import com.example.mockplatform.dto.MatchCondition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MatchConditionMatcherTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private MatchCondition condition(String source, String field, String operator, String valueJson)
            throws Exception {
        return new MatchCondition(source, field, operator,
                valueJson == null ? null : mapper.readTree(valueJson));
    }

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    @Test
    void normalisesSourcesOperatorsAndBodyPaths() throws Exception {
        List<MatchCondition> normalized = MatchConditionMatcher.normalize(List.of(
                condition("header", "X-Channel", "EQUALS", "\"blue\""),
                condition("Query", "scene", "Regex", "\"^pay_\\\\d+$\""),
                condition("body", "order.items[0].sku", "CONTAINS", "\"A1\""),
                condition("body", "$['a.b']", "exists", null)));

        assertThat(normalized).extracting(MatchCondition::source)
                .containsExactly("HEADER", "QUERY", "BODY", "BODY");
        assertThat(normalized).extracting(MatchCondition::operator)
                .containsExactly("equals", "regex", "contains", "exists");
        assertThat(normalized.get(2).field()).isEqualTo("$.order.items[0].sku");
        assertThat(normalized.get(3).field()).isEqualTo("$['a.b']");
        assertThat(normalized.get(3).value()).isNull();
    }

    @Test
    void evaluatesEveryHeaderAndQueryOperator() throws Exception {
        Map<String, List<String>> headers = Map.of("X-Channel", List.of("blue", "green"));
        Map<String, List<String>> query = Map.of("scene", List.of("pay_42"), "page", List.of("2"));

        assertThat(MatchConditionMatcher.matches(List.of(
                condition("HEADER", "x-channel", "equals", "\"BLUE\""),
                condition("HEADER", "X-Channel", "contains", "\"lu\""),
                condition("HEADER", "X-Channel", "regex", "\"^bl\""),
                condition("HEADER", "X-Channel", "notEquals", "\"red\""),
                condition("HEADER", "X-Channel", "exists", null),
                condition("QUERY", "scene", "equals", "\"pay_42\""),
                condition("QUERY", "scene", "regex", "\"^pay_\\\\d+$\""),
                condition("QUERY", "missing", "notExists", null)
        ), headers, query, null)).isTrue();

        assertThat(MatchConditionMatcher.matches(List.of(
                condition("HEADER", "X-Channel", "equals", "\"red\""),
                condition("HEADER", "X-Channel", "regex", "\"zzz\""),
                condition("HEADER", "X-Channel", "notEquals", "\"blue\""),
                condition("HEADER", "missing", "exists", null)
        ), headers, query, null)).isFalse();
    }

    @Test
    void evaluatesBodyPathsAndScalarComparisons() throws Exception {
        JsonNode body = json("""
                {"order":{"amount":"1000.00","items":[{"sku":"A1"}]},"vip":true}
                """);

        assertThat(MatchConditionMatcher.matches(List.of(
                condition("BODY", "$.order.amount", "equals", "1000"),
                condition("BODY", "$.order.amount", "notEquals", "\"999\""),
                condition("BODY", "$.order.amount", "regex", "\"^\\\\d+\\\\.\\\\d{2}$\""),
                condition("BODY", "$.order.items[0].sku", "equals", "\"A1\""),
                condition("BODY", "$['order']['items'][0].sku", "contains", "\"A\""),
                condition("BODY", "$.vip", "equals", "true"),
                condition("BODY", "$.order.missing", "notExists", null)
        ), Map.of(), Map.of(), body)).isTrue();

        List<MatchConditionMatcher.Failure> failures = MatchConditionMatcher.evaluate(List.of(
                condition("BODY", "$.order.amount", "equals", "999"),
                condition("BODY", "$.order.missing", "exists", null)
        ), Map.of(), Map.of(), body);
        assertThat(failures).hasSize(2);
        assertThat(failures).extracting(MatchConditionMatcher.Failure::field)
                .containsExactly("$.order.amount", "$.order.missing");
    }

    @Test
    void combinesAllSourcesAsAnd() throws Exception {
        JsonNode body = json("{\"order\":{\"amount\":1000}}");
        List<MatchCondition> conditions = List.of(
                condition("HEADER", "X-Channel", "equals", "\"blue\""),
                condition("QUERY", "scene", "regex", "\"^pay_\""),
                condition("BODY", "$.order.amount", "equals", "1000"));

        assertThat(MatchConditionMatcher.matches(conditions,
                Map.of("X-Channel", List.of("blue")),
                Map.of("scene", List.of("pay_1")), body)).isTrue();
        assertThat(MatchConditionMatcher.matches(conditions,
                Map.of(), Map.of("scene", List.of("pay_1")), body)).isFalse();
        assertThat(MatchConditionMatcher.matches(conditions,
                Map.of("X-Channel", List.of("blue")), Map.of(), body)).isFalse();
        assertThat(MatchConditionMatcher.matches(conditions,
                Map.of("X-Channel", List.of("blue")), Map.of("scene", List.of("pay_1")),
                json("{\"order\":{\"amount\":1}}"))).isFalse();
    }

    @Test
    void emptyConditionsKeepLegacyBehaviour() {
        assertThat(MatchConditionMatcher.matches(null, Map.of(), Map.of(), null)).isTrue();
        assertThat(MatchConditionMatcher.matches(List.of(), Map.of(), Map.of(), null)).isTrue();
        assertThat(MatchConditionMatcher.needsBody(null)).isFalse();
        assertThat(MatchConditionMatcher.needsBody(List.of())).isFalse();
    }

    @Test
    void malformedStoredConditionsFailClosedInsteadOfThrowing() throws Exception {
        MatchCondition unknownOperator =
                new MatchCondition("HEADER", "X-Channel", "between", mapper.readTree("\"blue\""));
        MatchCondition unknownSource =
                new MatchCondition("COOKIE", "sid", "equals", mapper.readTree("\"abc\""));

        assertThat(MatchConditionMatcher.matches(List.of(unknownOperator),
                Map.of("X-Channel", List.of("blue")), Map.of(), null)).isFalse();
        assertThat(MatchConditionMatcher.matches(List.of(unknownSource),
                Map.of("X-Channel", List.of("blue")), Map.of(), null)).isFalse();
    }

    @Test
    void rejectsInvalidInputWithReadableMessages() {
        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("COOKIE", "sid", "equals", mapper.readTree("\"a\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("source must be one of");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("HEADER", "X", "between", mapper.readTree("\"a\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operator must be one of");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("HEADER", "X", "regex", mapper.readTree("\"[\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a valid regular expression");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("BODY", "order..amount", "equals", mapper.readTree("1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("recursive descent");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("BODY", "items[*].sku", "equals", mapper.readTree("\"A\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("wildcard");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("BODY", "order.amount[", "equals", mapper.readTree("1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unclosed");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("HEADER", "X", "exists", mapper.readTree("\"a\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be omitted");

        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("HEADER", "X", "equals", null))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("value is required");

        List<MatchCondition> tooMany = new ArrayList<>();
        for (int i = 0; i < MatchConditionMatcher.MAX_CONDITIONS + 1; i++) {
            tooMany.add(new MatchCondition("HEADER", "X-" + i, "exists", null));
        }
        assertThatThrownBy(() -> MatchConditionMatcher.normalize(tooMany))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at most");
    }
}
