package com.example.mockplatform.service;

import com.example.mockplatform.dto.MatchCondition;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Validates and evaluates optional {@code matchConditions}.
 *
 * <p>Unlike the legacy {@code matchHeaders}/{@code matchQuery} maps (always "contains") and
 * {@code bodyMatchType}, every condition carries an explicit operator. Sources are header,
 * query and JSON body; body fields use a JSONPath subset: {@code $}, dotted fields,
 * {@code [0]} indexes and {@code ['quoted.key']} bracket fields. A rule without conditions
 * behaves exactly as before, and conditions are ANDed with each other and every legacy matcher.
 * Invalid regexes and JSONPaths are rejected at save time so they can never fail at runtime.</p>
 */
public final class MatchConditionMatcher {

    public static final int MAX_CONDITIONS = 50;
    private static final int MAX_FIELD_LENGTH = 256;
    private static final int MAX_VALUE_LENGTH = 4096;
    private static final int MAX_REGEX_LENGTH = 512;

    private static final Set<String> SOURCES = new LinkedHashSet<>(List.of(
            "HEADER", "QUERY", "BODY", "GRAPHQL_OPERATION"));
    private static final Set<String> OPERATORS = new LinkedHashSet<>(List.of(
            "equals", "notEquals", "contains", "regex", "exists", "notExists"));

    /** 匿名操作（无名字）解析为空串，isPresent 与 equals "" 可区分「非 GraphQL」。 */
    private static final Pattern GRAPHQL_NAMED_OPERATION = Pattern.compile(
            "(?:^|\\}\\s*)(?:query|mutation|subscription)\\s+([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern GRAPHQL_ANONYMOUS = Pattern.compile(
            "^\\s*(?:query|mutation|subscription)?\\s*\\{");

    private MatchConditionMatcher() {
    }

    /** One failed condition, phrased for the invocation-log diagnostics panel. */
    public record Failure(String type, String field, String operator, String expected,
                          String actual, String message) {
    }

    public static Set<String> sources() {
        return Set.copyOf(SOURCES);
    }

    public static Set<String> operators() {
        return Set.copyOf(OPERATORS);
    }

    /**
     * Upper bounds and canonical spelling. A blank list means "no conditions" and keeps legacy
     * rules untouched.
     *
     * @throws IllegalArgumentException with a user-facing message when any condition is invalid
     */
    public static List<MatchCondition> normalize(List<MatchCondition> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        if (input.size() > MAX_CONDITIONS) {
            throw new IllegalArgumentException(
                    "supports at most " + MAX_CONDITIONS + " conditions");
        }
        List<MatchCondition> normalized = new ArrayList<>(input.size());
        for (int i = 0; i < input.size(); i++) {
            MatchCondition condition = input.get(i);
            String label = "condition[" + i + "]";
            if (condition == null) {
                throw new IllegalArgumentException(label + " must not be null");
            }
            String source = normalizeSource(condition.source(), label);
            String field = normalizeField(source, condition.field(), label);
            String operator = normalizeOperator(condition.operator(), label);
            JsonNode value = condition.value();
            switch (operator) {
                case "exists", "notExists" -> {
                    if (value != null && !value.isNull()) {
                        throw new IllegalArgumentException(
                                label + ".value must be omitted for operator " + operator);
                    }
                    value = null;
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
                default -> {
                    if (value == null || value.isNull()) {
                        throw new IllegalArgumentException(
                                label + ".value is required for operator " + operator);
                    }
                    if (!value.isValueNode()) {
                        throw new IllegalArgumentException(
                                label + ".value must be a JSON scalar for operator " + operator);
                    }
                    if (value.asText().length() > MAX_VALUE_LENGTH) {
                        throw new IllegalArgumentException(
                                label + ".value must be at most " + MAX_VALUE_LENGTH + " characters");
                    }
                }
            }
            normalized.add(new MatchCondition(source, field, operator, value));
        }
        return List.copyOf(normalized);
    }

    private static String normalizeSource(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + ".source must not be blank");
        }
        String source = raw.trim().toUpperCase(Locale.ROOT);
        if (!SOURCES.contains(source)) {
            throw new IllegalArgumentException(
                    label + ".source must be one of " + String.join(" / ", SOURCES));
        }
        return source;
    }

    private static String normalizeField(String source, String raw, String label) {
        if ("GRAPHQL_OPERATION".equals(source)) {
            // 操作名来自请求本身，字段名不参与比较。
            return null;
        }
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(label + ".field must not be blank");
        }
        String field = raw.trim();
        if (field.length() > MAX_FIELD_LENGTH) {
            throw new IllegalArgumentException(
                    label + ".field must be at most " + MAX_FIELD_LENGTH + " characters");
        }
        if ("BODY".equals(source)) {
            return canonicalJsonPath(field, label);
        }
        if (field.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(
                    label + ".field must not contain whitespace for source " + source);
        }
        return field;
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

    // ------------------------------------------------------------------ JSONPath

    private record PathToken(String name, Integer index) {
        static PathToken field(String name) {
            return new PathToken(name, null);
        }

        static PathToken index(int index) {
            return new PathToken(null, index);
        }
    }

    /** Canonical JSONPath: {@code $.a.b[0]['c.d']}. Throws a readable message. */
    static String canonicalJsonPath(String raw, String label) {
        List<PathToken> tokens = parseJsonPath(raw, label);
        StringBuilder canonical = new StringBuilder("$");
        boolean afterIndex = false;
        for (PathToken token : tokens) {
            if (token.name() != null) {
                String name = token.name();
                if (isSimpleField(name) && !afterIndex) {
                    canonical.append('.').append(name);
                } else if (isSimpleField(name)) {
                    canonical.append('.').append(name);
                } else {
                    canonical.append("['").append(name.replace("'", "\\'")).append("']");
                }
                afterIndex = false;
            } else {
                canonical.append('[').append(token.index()).append(']');
                afterIndex = true;
            }
        }
        return canonical.toString();
    }

    private static boolean isSimpleField(String name) {
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = Character.isLetterOrDigit(c) || c == '_' || c == '-' || c == '$';
            if (!ok) {
                return false;
            }
        }
        return !name.isEmpty();
    }

    private static List<PathToken> parseJsonPath(String raw, String label) {
        String path = raw.trim();
        if (path.startsWith("$")) {
            path = path.substring(1);
        }
        if (path.startsWith(".")) {
            path = path.substring(1);
        }
        if (path.isBlank()) {
            throw new IllegalArgumentException(label + ".field must not be blank");
        }
        if (path.contains("..")) {
            throw new IllegalArgumentException(
                    label + ".field does not support recursive descent ('..')");
        }
        List<PathToken> tokens = new ArrayList<>();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            if (c == '.') {
                if (name.length() == 0) {
                    throw new IllegalArgumentException(label + ".field has an empty segment");
                }
                tokens.add(PathToken.field(name.toString()));
                name.setLength(0);
                if (i == path.length() - 1) {
                    throw new IllegalArgumentException(label + ".field must not end with '.'");
                }
            } else if (c == '[') {
                if (name.length() > 0) {
                    tokens.add(PathToken.field(name.toString()));
                    name.setLength(0);
                }
                int close = path.indexOf(']', i + 1);
                if (close < 0) {
                    throw new IllegalArgumentException(label + ".field has an unclosed '['");
                }
                String index = path.substring(i + 1, close).trim();
                if (index.matches("\\d+")) {
                    tokens.add(PathToken.index(Integer.parseInt(index)));
                } else if ((index.startsWith("'") && index.endsWith("'"))
                        || (index.startsWith("\"") && index.endsWith("\""))) {
                    String key = index.substring(1, index.length() - 1);
                    if (key.isEmpty()) {
                        throw new IllegalArgumentException(
                                label + ".field has an empty bracket name");
                    }
                    tokens.add(PathToken.field(key));
                } else if ("*".equals(index)) {
                    throw new IllegalArgumentException(
                            label + ".field does not support wildcard '[*]'");
                } else {
                    throw new IllegalArgumentException(
                            label + ".field bracket must be [0] or ['name'] / [\"name\"]");
                }
                i = close;
                if (i + 1 < path.length() && path.charAt(i + 1) == '.') {
                    i++;
                } else if (i + 1 < path.length() && path.charAt(i + 1) != '[') {
                    throw new IllegalArgumentException(
                            label + ".field must use '.' between a closing ']' and a field");
                }
            } else if (c == ']') {
                throw new IllegalArgumentException(label + ".field has an unexpected ']'");
            } else if (Character.isWhitespace(c)) {
                throw new IllegalArgumentException(label + ".field must not contain whitespace");
            } else if (c == '*') {
                throw new IllegalArgumentException(label + ".field does not support wildcards");
            } else {
                name.append(c);
            }
        }
        if (name.length() > 0) {
            tokens.add(PathToken.field(name.toString()));
        }
        if (tokens.isEmpty()) {
            throw new IllegalArgumentException(label + ".field must not be blank");
        }
        return tokens;
    }

    /** Reads a validated JSONPath; returns null when any segment is missing. */
    public static JsonNode readPath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return null;
        }
        List<PathToken> tokens;
        try {
            tokens = parseJsonPath(path, "field");
        } catch (IllegalArgumentException e) {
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

    // ------------------------------------------------------------------ evaluate

    /** Returns every failed condition; an empty list means the whole condition set matched. */
    public static List<Failure> evaluate(List<MatchCondition> conditions,
                                         Map<String, List<String>> headers,
                                         Map<String, List<String>> query,
                                         JsonNode body) {
        List<Failure> failures = new ArrayList<>();
        if (conditions == null || conditions.isEmpty()) {
            return failures;
        }
        for (MatchCondition condition : conditions) {
            Failure failure = evaluate(condition, headers, query, body);
            if (failure != null) {
                failures.add(failure);
            }
        }
        return failures;
    }

    /** Cheap check used by callers that only need a boolean. */
    public static boolean matches(List<MatchCondition> conditions,
                                  Map<String, List<String>> headers,
                                  Map<String, List<String>> query,
                                  JsonNode body) {
        return evaluate(conditions, headers, query, body).isEmpty();
    }

    /** True when any condition needs the request body parsed as JSON. */
    public static boolean needsBody(List<MatchCondition> conditions) {
        if (conditions == null) {
            return false;
        }
        for (MatchCondition condition : conditions) {
            if (condition != null && "BODY".equalsIgnoreCase(condition.source())) {
                return true;
            }
        }
        return false;
    }

    /** True when any condition needs the GraphQL operation name (body parsed leniently). */
    public static boolean needsGraphql(List<MatchCondition> conditions) {
        if (conditions == null) {
            return false;
        }
        for (MatchCondition condition : conditions) {
            if (condition != null && "GRAPHQL_OPERATION".equalsIgnoreCase(condition.source())) {
                return true;
            }
        }
        return false;
    }

    /**
     * GraphQL 操作名：GET 走查询参数（{@code operationName} 优先，其次解析 {@code query} 文本）；
     * POST 走请求体 JSON（{@code operationName} 字段优先，其次解析 {@code query} 文本）。
     * 返回 null 表示「不是 GraphQL 请求」；匿名操作返回空串。
     */
    public static String graphqlOperation(Map<String, List<String>> query, JsonNode body) {
        List<String> named = valuesOf(query, "operationName");
        if (named != null && !named.isEmpty() && !named.get(0).isBlank()) {
            return named.get(0).trim();
        }
        List<String> queryText = valuesOf(query, "query");
        if (queryText != null && !queryText.isEmpty() && !queryText.get(0).isBlank()) {
            return parseOperationName(queryText.get(0));
        }
        if (body != null && body.isObject()) {
            JsonNode operationName = body.get("operationName");
            if (operationName != null && operationName.isTextual() && !operationName.asText().isBlank()) {
                return operationName.asText().trim();
            }
            JsonNode queryNode = body.get("query");
            if (queryNode != null && queryNode.isTextual() && !queryNode.asText().isBlank()) {
                return parseOperationName(queryNode.asText());
            }
        }
        return null;
    }

    private static String parseOperationName(String queryText) {
        java.util.regex.Matcher named = GRAPHQL_NAMED_OPERATION.matcher(queryText);
        if (named.find()) {
            return named.group(1);
        }
        if (GRAPHQL_ANONYMOUS.matcher(queryText).find()) {
            return "";
        }
        return null;
    }

    private static Failure evaluate(MatchCondition condition,
                                    Map<String, List<String>> headers,
                                    Map<String, List<String>> query,
                                    JsonNode body) {
        if (condition == null) {
            return new Failure("CONDITION", null, null, null, null, "条件为空");
        }
        String source = condition.source() == null ? "" : condition.source().toUpperCase(Locale.ROOT);
        String field = condition.field();
        String operator = condition.operator();
        JsonNode expected = condition.value();
        if ("BODY".equals(source)) {
            JsonNode actual;
            try {
                actual = readPath(body, field);
            } catch (IllegalArgumentException e) {
                return failure(source, field, operator, expected, null,
                        "规则字段路径不合法：" + e.getMessage());
            }
            return evaluateBody(operator, field, expected, actual);
        }
        if ("GRAPHQL_OPERATION".equals(source)) {
            String actual = graphqlOperation(query, body);
            if (actual == null) {
                if ("notExists".equals(operator)) {
                    return null;
                }
                return failure(source, field, operator, expected, null,
                        "请求不是 GraphQL 请求（没有可解析的 operationName/query）");
            }
            if ("exists".equals(operator)) {
                return null;
            }
            if ("notExists".equals(operator)) {
                return failure(source, field, operator, expected, actual,
                        "请求是 GraphQL 操作「" + actual + "」，条件要求非 GraphQL 请求");
            }
            String needle = textOf(expected);
            boolean matched;
            switch (operator) {
                case "equals" -> matched = equalsIgnoreCase(actual, needle);
                case "notEquals" -> matched = !equalsIgnoreCase(actual, needle);
                case "contains" -> matched = containsIgnoreCase(actual, needle);
                case "regex" -> matched = regexFind(actual, needle);
                default -> matched = false;
            }
            if (matched) {
                return null;
            }
            return failure(source, field, operator, expected, actual,
                    "GraphQL 操作名「" + actual + "」不满足 " + operator + " 条件");
        }
        Map<String, List<String>> sourceMap = "HEADER".equals(source) ? headers : query;
        List<String> values = valuesOf(sourceMap, field);
        boolean present = values != null;
        if ("exists".equals(operator)) {
            return present ? null : failure(source, field, operator, expected, null,
                    ("HEADER".equals(source) ? "缺少请求头 " : "缺少查询参数 ") + field);
        }
        if ("notExists".equals(operator)) {
            return present ? failure(source, field, operator, expected,
                    String.join(",", values), field + " 应不存在，但请求中存在") : null;
        }
        if (!present) {
            return failure(source, field, operator, expected, null,
                    ("HEADER".equals(source) ? "缺少请求头 " : "缺少查询参数 ") + field);
        }
        String needle = textOf(expected);
        boolean matched;
        switch (operator) {
            case "equals" -> matched = anyValue(values, value -> equalsIgnoreCase(value, needle));
            case "notEquals" -> matched = !anyValue(values, value -> equalsIgnoreCase(value, needle));
            case "contains" -> matched = anyValue(values, value -> containsIgnoreCase(value, needle));
            case "regex" -> matched = anyValue(values, value -> regexFind(value, needle));
            default -> matched = false;
        }
        if (matched) {
            return null;
        }
        return failure(source, field, operator, expected, String.join(",", values),
                "查询参数/请求头 " + field + " 不满足 " + operator + " 条件");
    }

    private static Failure evaluateBody(String operator, String field, JsonNode expected,
                                        JsonNode actual) {
        if ("exists".equals(operator)) {
            return actual != null ? null : failure("BODY", field, operator, expected, null,
                    "字段不存在");
        }
        if ("notExists".equals(operator)) {
            return actual == null ? null : failure("BODY", field, operator, expected,
                    textOf(actual), "字段应不存在，但请求体中存在");
        }
        if (actual == null) {
            return failure("BODY", field, operator, expected, null, "字段不存在");
        }
        boolean matched;
        switch (operator) {
            case "equals" -> matched = scalarEquals(expected, actual);
            case "notEquals" -> matched = !scalarEquals(expected, actual);
            case "contains" -> matched = textOf(actual).contains(textOf(expected));
            case "regex" -> matched = regexFind(textOf(actual), textOf(expected));
            default -> matched = false;
        }
        if (matched) {
            return null;
        }
        return failure("BODY", field, operator, expected, textOf(actual),
                "字段值不满足 " + operator + " 条件");
    }

    private static List<String> valuesOf(Map<String, List<String>> map, String field) {
        if (map == null || field == null) {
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

    public static boolean regexFind(String value, String regex) {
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
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isNumber() || node.isBoolean()) {
            return node.asText();
        }
        return node.toString();
    }

    private static Failure failure(String source, String field, String operator, JsonNode expected,
                                   String actual, String message) {
        return new Failure(source, field, operator, textOf(expected), actual, message);
    }

    /** Normalizes servlet parameter arrays into the map shape used by the matcher. */
    public static Map<String, List<String>> fromArrays(Map<String, String[]> parameters) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (parameters == null) {
            return result;
        }
        for (Map.Entry<String, String[]> entry : parameters.entrySet()) {
            String[] values = entry.getValue();
            List<String> list = new ArrayList<>();
            if (values != null) {
                java.util.Collections.addAll(list, values);
            }
            result.put(entry.getKey(), list);
        }
        return result;
    }
}
