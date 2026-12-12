package com.example.mockplatform.service;

import com.example.mockplatform.dto.BodyCondition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BodyConditionMatcherTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(String text) throws Exception {
        return mapper.readTree(text);
    }

    private BodyCondition condition(String path, String operator, String valueJson) throws Exception {
        return new BodyCondition(path, operator,
                valueJson == null ? null : mapper.readTree(valueJson));
    }

    @Test
    void readsNestedObjectsAndArrayIndexes() throws Exception {
        JsonNode body = json("""
                {"order":{"amount":1299.5,"items":[{"sku":"A1"},{"sku":"B2"}]},"batchNo":"B-9"}
                """);

        assertThat(BodyConditionMatcher.readPath(body, "order.amount").asDouble()).isEqualTo(1299.5);
        assertThat(BodyConditionMatcher.readPath(body, "order.items[1].sku").asText()).isEqualTo("B2");
        assertThat(BodyConditionMatcher.readPath(body, "$.batchNo").asText()).isEqualTo("B-9");
        assertThat(BodyConditionMatcher.readPath(body, "order.missing")).isNull();
        assertThat(BodyConditionMatcher.readPath(body, "order.items[5]")).isNull();
    }

    @Test
    void evaluatesComparisonOperatorsIncludingNumericStrings() throws Exception {
        JsonNode body = json("{\"amount\":\"1000.00\",\"batchNo\":\"B-20261212\",\"vip\":true}");
        assertThat(BodyConditionMatcher.evaluate(List.of(
                condition("amount", "gte", "1000"),
                condition("amount", "lt", "1000.01"),
                condition("batchNo", "regex", "\"B-\\\\d{8}\""),
                condition("vip", "equals", "true"),
                condition("orderNo", "exists", "false")
        ), body)).isEmpty();

        assertThat(BodyConditionMatcher.evaluate(List.of(
                condition("amount", "notEquals", "999"),
                condition("vip", "exists", "true"),
                condition("vip", "notEquals", "false")
        ), body)).isEmpty();
    }

    @Test
    void reportsEveryFailedConditionWithPathOperatorAndActualValue() throws Exception {
        JsonNode body = json("{\"amount\":100,\"batchNo\":\"B-1\"}");
        List<BodyConditionMatcher.Failure> failures = BodyConditionMatcher.evaluate(List.of(
                condition("amount", "gt", "100"),
                condition("batchNo", "regex", "\"B-\\\\d{8}\""),
                condition("orderNo", "exists", null)
        ), body);

        assertThat(failures).hasSize(3);
        assertThat(failures).extracting(BodyConditionMatcher.Failure::path)
                .containsExactly("amount", "batchNo", "orderNo");
        assertThat(failures).extracting(BodyConditionMatcher.Failure::operator)
                .containsExactly("gt", "regex", "exists");
        assertThat(failures.get(0).actual()).isEqualTo("100");
    }

    @Test
    void normalisesOperatorsAndPaths() throws Exception {
        List<BodyCondition> normalized = BodyConditionMatcher.normalize(List.of(
                new BodyCondition("$.order.items[0].sku", "NOTEQUALS", mapper.readTree("\"A\"")),
                new BodyCondition("amount", "GTE", mapper.readTree("\"100\""))));

        assertThat(normalized.get(0).path()).isEqualTo("order.items[0].sku");
        assertThat(normalized.get(0).operator()).isEqualTo("notEquals");
        assertThat(normalized.get(1).operator()).isEqualTo("gte");
        assertThat(BodyConditionMatcher.normalize(null)).isEmpty();
        assertThat(BodyConditionMatcher.normalize(List.of())).isEmpty();
    }

    @Test
    void rejectsInvalidConditionsBeforeTheyAreStored() {
        assertThatThrownBy(() -> BodyConditionMatcher.normalize(List.of(
                new BodyCondition("amount", "between", mapper.readTree("1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("operator must be one of");

        assertThatThrownBy(() -> BodyConditionMatcher.normalize(List.of(
                new BodyCondition("order..amount", "equals", mapper.readTree("1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty segment");

        assertThatThrownBy(() -> BodyConditionMatcher.normalize(List.of(
                new BodyCondition("batchNo", "regex", mapper.readTree("\"[\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not a valid regular expression");

        assertThatThrownBy(() -> BodyConditionMatcher.normalize(List.of(
                new BodyCondition("amount", "gte", mapper.readTree("\"many\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be a number");
    }
}
