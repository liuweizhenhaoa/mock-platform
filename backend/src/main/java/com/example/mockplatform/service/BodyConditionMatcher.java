package com.example.mockplatform.service;

import com.example.mockplatform.dto.BodyCondition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates, normalises and evaluates {@code matchBody} JSON conditions.
 *
 * <p>Supported operators: {@code equals}, {@code notEquals}, {@code gt}, {@code gte},
 * {@code lt}, {@code lte}, {@code regex} and {@code exists}. Field paths use dots for nested
 * objects and brackets for array indexes ({@code order.amount}, {@code items[0].sku}). A rule
 * without conditions keeps the previous behaviour; conditions are ANDed with every other
 * matcher and with each other.</p>
 */
public final class BodyConditionMatcher {

    public static final int MAX_CONDITIONS = 50;
    private static final int MAX_PATH_LENGTH = 256;
    private static final int MAX_REGEX_LENGTH = 512;
    private static final Set<String> OPERATORS = new LinkedHashSet<>(List.of(
            "equals", "notEquals", "gt", "gte", "lt", "lte", "regex", "exists"));

    private BodyConditionMatcher() {
    }

    /** One failed condition, already phrased for the invocation-log diagnostics panel. */
    public record Failure(String type, String path, String operator, String expected,
                          String actual, String message) {
    }

    public static Set<String> operators() {
        return Set.copyOf(OPERATORS);
    }

    /**
     * Upper bounds and canonical operator/path spelling. A blank list means "no matchBody" and
     * lets legacy rules behave exactly as before.
     *
     * @throws IllegalArgumentException with a user-facing message when any condition is invalid
     */
    public static List<BodyCondition> normalize(List<BodyCondition> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        if (input.size() > MAX_CONDITIONS) {
            throw new IllegalArgumentException(
                    "matchBody supports at most " + MAX_CONDITIONS + " conditions");
        }
        List<BodyCondition> normalized = new ArrayList<>(input.size());
        for (int i = 0; i < input.size(); i++) {
            BodyCondition condition = input.get(i);
            String label = "matchBody[" + i + "]";
            if (condition == null) {
                throw new IllegalArgumentException(label + " must not be null");
            }
            String path = normalizePath(condition.path(), label);
            String operator = normalizeOperator(condition.operator(), label);
            JsonNode value = condition.value();
            switch (operator) {
                case "exists" -> {
                    if (value != null && !value.isNull() && !value.isBoolean()) {
                        throw new IllegalArgumentException(
                                label + ".value must be true/false for operator exists");
                    }
                    value = value == null || value.isNull() ? BooleanNode.TRUE : value;
                }
                case "regex" -> {
                    if (value == null || !value.isTextual() || value.asText().isBlank()) {
                        throw new IllegalArgumentException(
                                label + ".value must be a non-blank string for operator regex");
                    }
                    if (value.asText().length() > MAX_REGEX_LENGTH) {
                        throw new IllegalArgumentException(
                                label + ".value must be at most " + MAX_REGEX_LENGTH + " characters");
                    }
                    try {
                        Pattern.compile(value.asText());
                    } catch (PatternSyntaxException e) {
                        throw new IllegalArgumentException(
                                label + ".value is not a valid regular expression: "
                                        + e.getDescription());
                    }
                }
                case "gt", "gte", "lt", "lte" -> {
                    if (value == null || decimalValue(value) == null) {
                        throw new IllegalArgumentException(
                                label + ".value must be a number for operator " + operator);
                    }
                }
                default -> {
                    if (value == null || value.isNull()) {
                        throw new IllegalArgumentException(
                                label + ".value is required for operator " + operator);
                    }
                    if (!value.isValueNode()) {
                        throw new IllegalArgumentException(
                                label + ".value must be a JSON scalar for operator " + operator);
                    }
                }
            }
            normalized.add(new BodyCondition(path, operator, value));
        }
        return List.copyOf(normalized);
    }

    private static String normalizeOperator(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + ".operator must not be blank");
        }
        String probe = raw.trim().toLowerCase(Locale.ROOT)
                .replace("-", "").replace("_", "");
        for (String operator : OPERATORS) {
            if (operator.toLowerCase(Locale.ROOT).equals(probe)) {
                return operator;
            }
        }
        throw new IllegalArgumentException(label + ".operator must be one of "
                + String.join(" / ", OPERATORS));
    }

    private static String normalizePath(String raw, String label) {
        List<PathToken> tokens = parsePath(raw, label);
        StringBuilder canonical = new StringBuilder();
        for (PathToken token : tokens) {
            if (token.name() != null) {
                if (canonical.length() > 0) {
                    canonical.append('.');
                }
                canonical.append(token.name());
            } else {
                canonical.append('[').append(token.index()).append(']');
            }
        }
        String path = canonical.toString();
        if (path.length() > MAX_PATH_LENGTH) {
            throw new IllegalArgumentException(
                    label + ".path must be at most " + MAX_PATH_LENGTH + " characters");
        }
        return path;
    }

    private static List<PathToken> parsePath(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + ".path must not be blank");
        }
        String path = raw.trim();
        if (path.startsWith("$")) {
            path = path.substring(1);
        }
        if (path.startsWith(".")) {
            path = path.substring(1);
        }
        if (path.isBlank()) {
            throw new IllegalArgumentException(label + ".path must not be blank");
        }
        List<PathToken> tokens = new ArrayList<>();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '.') {
                if (name.length() == 0) {
                    throw new IllegalArgumentException(label + ".path has an empty segment");
                }
                tokens.add(PathToken.field(name.toString()));
                name.setLength(0);
                if (i == path.length() - 1) {
                    throw new IllegalArgumentException(label + ".path must not end with '.'");
                }
            } else if (c == '[') {
                if (name.length() > 0) {
                    tokens.add(PathToken.field(name.toString()));
                    name.setLength(0);
                }
                int close = path.indexOf(']', i + 1);
                if (close < 0) {
                    throw new IllegalArgumentException(label + ".path has an unclosed '['");
                }
                String index = path.substring(i + 1, close).trim();
                if (!index.matches("\\d+")) {
                    throw new IllegalArgumentException(
                            label + ".path array index must be a non-negative integer");
                }
                tokens.add(PathToken.index(Integer.parseInt(index)));
                i = close;
                if (i + 1 < path.length() && path.charAt(i + 1) == '.') {
                    i++;
                } else if (i + 1 < path.length() && path.charAt(i + 1) != '[') {
                    throw new IllegalArgumentException(
                            label + ".path must use '.' between a closing ']' and a field");
                }
            } else if (c == ']') {
                throw new IllegalArgumentException(label + ".path has an unexpected ']'");
            } else {
                if (Character.isWhitespace(c)) {
                    throw new IllegalArgumentException(label + ".path must not contain whitespace");
                }
                name.append(c);
            }
        }
        if (name.length() > 0) {
            tokens.add(PathToken.field(name.toString()));
        }
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException(label + ".path must not be blank");
        }
        return tokens;
    }

    /** Returns every failed condition; an empty list means the whole matchBody matched. */
    public static List<Failure> evaluate(List<BodyCondition> conditions, JsonNode body) {
        List<Failure> failures = new ArrayList<>();
        if (conditions == null || conditions.isEmpty() || body == null) {
            return failures;
        }
        for (BodyCondition condition : conditions) {
            Failure failure = evaluate(condition, body);
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    private static Failure evaluate(BodyCondition condition, JsonNode body) {
        String path = condition.path();
        String operator = condition.operator();
        JsonNode expected = condition.value();
        JsonNode actual;
        try {
            actual = readPath(body, path);
        } catch (IllegalArgumentException e) {
            return failure(operator, path, expected, null, "规则字段路径不合法：" + e.getMessage());
        }
        if ("exists".equals(operator)) {
            boolean shouldExist = expected == null || expected.isNull() || expected.asBoolean(true);
            boolean exists = actual != null;
            if (exists == shouldExist) {
                return null;
            }
            return failure(operator, path, expected, actual,
                    shouldExist ? "字段不存在" : "字段应不存在，但请求体中存在");
        }
        if (actual == null) {
            return failure(operator, path, expected, null, "字段不存在");
        }
        switch (operator) {
            case "equals" -> {
                return scalarEquals(expected, actual) ? null
                        : failure(operator, path, expected, actual, "字段值与期望值不相等");
            }
            case "notEquals" -> {
                return scalarEquals(expected, actual)
                        ? failure(operator, path, expected, actual, "字段值与期望值相等")
                        : null;
            }
            case "gt", "gte", "lt", "lte" -> {
                BigDecimal actualNumber = decimalValue(actual);
                BigDecimal expectedNumber = decimalValue(expected);
                if (actualNumber == null || expectedNumber == null) {
                    return failure(operator, path, expected, actual, "字段值或期望值不是数字");
                }
                int compare = actualNumber.compareTo(expectedNumber);
                boolean matched = switch (operator) {
                    case "gt" -> compare > 0;
                    case "gte" -> compare >= 0;
                    case "lt" -> compare < 0;
                    default -> compare <= 0;
                };
                return matched ? null
                        : failure(operator, path, expected, actual, "字段值不满足 " + operator);
            }
            case "regex" -> {
                if (expected == null || !expected.isTextual()) {
                    return failure(operator, path, expected, actual, "规则缺少正则表达式");
                }
                if (!actual.isValueNode() || actual.isNull()) {
                    return failure(operator, path, expected, actual, "字段值不是可匹配的标量");
                }
                try {
                    boolean matched = Pattern.compile(expected.asText())
                            .matcher(actual.asText()).matches();
                    return matched ? null
                            : failure(operator, path, expected, actual, "字段值不匹配正则表达式");
                } catch (PatternSyntaxException e) {
                    return failure(operator, path, expected, actual,
                            "规则正则表达式不合法：" + e.getDescription());
                }
            }
            default -> {
                return failure(operator, path, expected, actual, "不支持的操作符 " + operator);
            }
        }
    }

    private static Failure failure(String operator, String path, JsonNode expected,
                                   JsonNode actual, String message) {
        return new Failure("BODY_CONDITION", path, operator, describe(expected),
                describe(actual), message);
    }

    /** Reads a dotted/bracketed path. Returns null when any segment is missing. */
    public static JsonNode readPath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return null;
        }
        List<PathToken> tokens = parsePath(path, "path");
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
                int index = token.index();
                if (!node.isArray() || index >= node.size()) {
                    return null;
                }
                node = node.get(index);
            }
        }
        return node;
    }

    private static boolean scalarEquals(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        if (expected.isTextual() && actual.isTextual()) {
            return expected.textValue().equals(actual.textValue());
        }
        if (expected.isBoolean() && actual.isBoolean()) {
            return expected.booleanValue() == actual.booleanValue();
        }
        return expected.isNull() && actual.isNull();
    }

    private static BigDecimal decimalValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isNumber()) {
            return node.decimalValue();
        }
        if (node.isTextual()) {
            try {
                return new BigDecimal(node.asText().trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String describe(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return node.isTextual() ? node.asText() : node.toString();
    }

    private record PathToken(String name, Integer index) {
        private static PathToken field(String name) {
            return new PathToken(name, null);
        }

        private static PathToken index(int index) {
            return new PathToken(null, index);
        }
    }
}
