package com.example.mockagent.http;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Agent-side mirror of the platform's matchConditions evaluator. The agent decides locally
 * whether to rewrite a request, so header/query/body operator semantics must match the platform
 * exactly. Only successful matches are forwarded; a mismatch passes through untouched.
 */
final class MatchConditionMatcher {

    private MatchConditionMatcher() {
    }

    static boolean needsBody(List<AgentHttpRule.MatchCondition> conditions) {
        if (conditions == null) {
            return false;
        }
        for (AgentHttpRule.MatchCondition condition : conditions) {
            if (condition != null && "BODY".equalsIgnoreCase(condition.getSource())) {
                return true;
            }
        }
        return false;
    }

    /** True only when every condition passes; malformed conditions fail closed. */
    static boolean matches(List<AgentHttpRule.MatchCondition> conditions,
                           Map<String, List<String>> headers,
                           Map<String, List<String>> query,
                           JsonNode body) {
        if (conditions == null || conditions.isEmpty()) {
            return true;
        }
        for (AgentHttpRule.MatchCondition condition : conditions) {
            if (!matches(condition, headers, query, body)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(AgentHttpRule.MatchCondition condition,
                                   Map<String, List<String>> headers,
                                   Map<String, List<String>> query,
                                   JsonNode body) {
        if (condition == null || condition.getSource() == null
                || condition.getField() == null || condition.getOperator() == null) {
            return false;
        }
        String source = condition.getSource().trim().toUpperCase(Locale.ROOT);
        String field = condition.getField();
        String operator = normalizeOperator(condition.getOperator());
        JsonNode expected = condition.getValue();
        if ("BODY".equals(source)) {
            JsonNode actual = readPath(body, field);
            return matchesBody(operator, expected, actual);
        }
        if (!"HEADER".equals(source) && !"QUERY".equals(source)) {
            return false;
        }
        List<String> values = valuesOf("HEADER".equals(source) ? headers : query, field);
        boolean present = values != null;
        return switch (operator) {
            case "exists" -> present;
            case "notExists" -> !present;
            case "equals" -> present && anyValue(values, value -> equalsIgnoreCase(value, textOf(expected)));
            case "notEquals" -> present && !anyValue(values,
                    value -> equalsIgnoreCase(value, textOf(expected)));
            case "contains" -> present && anyValue(values,
                    value -> containsIgnoreCase(value, textOf(expected)));
            case "regex" -> present && anyValue(values, value -> regexFind(value, textOf(expected)));
            default -> false;
        };
    }

    private static boolean matchesBody(String operator, JsonNode expected, JsonNode actual) {
        return switch (operator) {
            case "exists" -> actual != null;
            case "notExists" -> actual == null;
            case "equals" -> actual != null && scalarEquals(expected, actual);
            case "notEquals" -> actual != null && !scalarEquals(expected, actual);
            case "contains" -> actual != null && textOf(actual).contains(textOf(expected));
            case "regex" -> actual != null && regexFind(textOf(actual), textOf(expected));
            default -> false;
        };
    }

    private static String normalizeOperator(String raw) {
        return raw.trim().toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    private static List<String> valuesOf(Map<String, List<String>> map, String field) {
        if (map == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(field)) {
                return entry.getValue() == null ? List.of() : entry.getValue();
            }
        }
        return null;
    }

    private static boolean anyValue(List<String> values, java.util.function.Predicate<String> test) {
        for (String value : values) {
            if (test.test(value == null ? "" : value)) {
                return true;
            }
        }
        return false;
    }

    private static boolean equalsIgnoreCase(String left, String right) {
        return left != null && left.equalsIgnoreCase(right == null ? "" : right);
    }

    private static boolean containsIgnoreCase(String left, String right) {
        return left != null && right != null
                && left.toLowerCase(Locale.ROOT).contains(right.toLowerCase(Locale.ROOT));
    }

    private static boolean regexFind(String value, String regex) {
        if (value == null || regex == null) {
            return false;
        }
        try {
            return Pattern.compile(regex).matcher(value).find();
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    private static boolean scalarEquals(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        if (expected.isNumber() || actual.isNumber()) {
            java.math.BigDecimal left = decimalValue(expected);
            java.math.BigDecimal right = decimalValue(actual);
            return left != null && right != null && left.compareTo(right) == 0;
        }
        if (expected.isBoolean() && actual.isBoolean()) {
            return expected.booleanValue() == actual.booleanValue();
        }
        if (expected.isNull() || actual.isNull()) {
            return expected.isNull() && actual.isNull();
        }
        if (expected.isValueNode() && actual.isValueNode()) {
            return expected.asText().equals(actual.asText());
        }
        return expected.equals(actual);
    }

    private static java.math.BigDecimal decimalValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            try {
                return new java.math.BigDecimal(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String textOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isTextual() || node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        return node.toString();
    }

    // ------------------------------------------------------------------ JSONPath

    private record PathToken(String name, Integer index) {
    }

    static JsonNode readPath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return null;
        }
        List<PathToken> tokens = new ArrayList<>();
        String probe = path.trim();
        if (probe.startsWith("$")) {
            probe = probe.substring(1);
        }
        if (probe.startsWith(".")) {
            probe = probe.substring(1);
        }
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < probe.length(); i++) {
            char c = probe.charAt(i);
            if (c == '.') {
                if (name.length() == 0) {
                    return null;
                }
                tokens.add(new PathToken(name.toString(), null));
                name.setLength(0);
                if (i == probe.length() - 1) {
                    return null;
                }
            } else if (c == '[') {
                if (name.length() > 0) {
                    tokens.add(new PathToken(name.toString(), null));
                    name.setLength(0);
                }
                int close = probe.indexOf(']', i + 1);
                if (close < 0) {
                    return null;
                }
                String index = probe.substring(i + 1, close).trim();
                if (index.matches("\\d+")) {
                    tokens.add(new PathToken(null, Integer.parseInt(index)));
                } else if ((index.startsWith("'") && index.endsWith("'"))
                        || (index.startsWith("\"") && index.endsWith("\""))) {
                    String key = index.substring(1, index.length() - 1);
                    if (key.isEmpty()) {
                        return null;
                    }
                    tokens.add(new PathToken(key, null));
                } else {
                    return null;
                }
                i = close;
                if (i + 1 < probe.length() && probe.charAt(i + 1) == '.') {
                    i++;
                } else if (i + 1 < probe.length() && probe.charAt(i + 1) != '[') {
                    return null;
                }
            } else if (c == ']' || Character.isWhitespace(c) || c == '*') {
                return null;
            } else {
                name.append(c);
            }
        }
        if (name.length() > 0) {
            tokens.add(new PathToken(name.toString(), null));
        }
        if (tokens.isEmpty()) {
            return null;
        }
        JsonNode node = root;
        for (PathToken token : tokens) {
            if (node == null) {
                return null;
            }
            if (token.name() != null) {
                if (!node.isObject()) {
                    return null;
                }
                node = node.get(token.name());
            } else {
                if (!node.isArray() || token.index() >= node.size()) {
                    return null;
                }
                node = node.get(token.index());
            }
        }
        return node;
    }
}
