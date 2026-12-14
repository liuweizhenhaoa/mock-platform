package com.example.mockagent.http;

import com.example.mockagent.AgentConfig;
import com.example.mockagent.MockAgent;
import com.example.mockagent.MockGate;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Rules for outbound HTTP rewriting, pulled from {@code /api/agent/http-rules}.
 *
 * <p>The matcher mirrors the platform's server-side semantics (path segments, case-insensitive
 * header containment, case-insensitive query equality, body NONE/EXACT/CONTAINS/JSON-subset and
 * the same specificity order) so a request that would match on the platform also matches locally.
 * The agent must decide locally: an unmatched request is passed through untouched and never
 * reaches the platform.</p>
 *
 * <p>Production handling: the fetch reads {@code X-Mock-Allowed}/{@code X-Mock-Reason}. When the
 * platform forbids mocking the cache is cleared and {@link MockGate} blocks every interceptor.</p>
 */
public final class HttpRuleRegistry {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    private static volatile List<AgentHttpRule> rules = List.of();

    private HttpRuleRegistry() {
    }

    public static void setRules(List<AgentHttpRule> newRules) {
        List<AgentHttpRule> copy = new ArrayList<>(newRules == null ? List.of() : newRules);
        copy.removeIf(rule -> rule == null || rule.getTargetHost() == null || rule.getTargetHost().isBlank());
        copy.sort(ORDER);
        rules = List.copyOf(copy);
    }

    public static List<AgentHttpRule> getRules() {
        return rules;
    }

    public static void clear() {
        rules = List.of();
    }

    static String httpRulesUrl(AgentConfig config) {
        String url = config.getServer() + "/api/agent/http-rules?projectCode="
                + URLEncoder.encode(config.getProjectCode(), StandardCharsets.UTF_8);
        if (config.getEnvironment() != null && !config.getEnvironment().isBlank()) {
            url += "&environment="
                    + URLEncoder.encode(config.getEnvironment().trim(), StandardCharsets.UTF_8);
        }
        return url;
    }

    /** One fetch result: the parsed rules plus the platform's production verdict. */
    record FetchResult(List<AgentHttpRule> rules, boolean allowed, String reason, boolean announced) {
    }

    static FetchResult fetch(AgentConfig config) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(httpRulesUrl(config)))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 404) {
            // Platform predates the endpoint: no outbound rules, capability unknown. Keep the
            // gate on the method-rule verdict instead of failing the refresh loop.
            return new FetchResult(List.of(), true, null, false);
        }
        if (response.statusCode() != 200) {
            throw new IllegalStateException("platform returned HTTP " + response.statusCode());
        }
        String allowedHeader = response.headers().firstValue("X-Mock-Allowed").orElse(null);
        boolean announced = allowedHeader != null;
        boolean allowed = announced
                ? Boolean.parseBoolean(allowedHeader.trim())
                : !config.isProductionEnvironment();
        String reason = response.headers().firstValue("X-Mock-Reason").orElse(null);
        List<AgentHttpRule> parsed = MAPPER.readValue(response.body(),
                new TypeReference<List<AgentHttpRule>>() {
                });
        return new FetchResult(parsed == null ? List.of() : parsed, allowed, reason, announced);
    }

    static void apply(FetchResult result) {
        if (!result.allowed()) {
            clear();
            MockGate.httpVerdict(false, result.reason());
            MockAgent.log("outbound HTTP mocking disabled for this environment"
                    + (result.reason() == null ? "" : " (" + result.reason() + ")")
                    + "; cached HTTP rules cleared");
            return;
        }
        setRules(result.rules());
        MockGate.httpVerdict(true, null);
    }

    public static void loadWithRetry(AgentConfig config) {
        int attempts = 5;
        for (int i = 1; i <= attempts; i++) {
            try {
                FetchResult result = fetch(config);
                apply(result);
                MockAgent.log("loaded " + result.rules().size() + " outbound HTTP rule(s) from "
                        + config.getServer());
                return;
            } catch (Exception e) {
                MockAgent.log("HTTP rule fetch attempt " + i + "/" + attempts + " failed: "
                        + e.getMessage());
                if (i < attempts) {
                    sleep(500);
                }
            }
        }
        MockAgent.log("could not load outbound HTTP rules, outbound requests pass through");
    }

    public static void refresh(AgentConfig config) {
        try {
            apply(fetch(config));
        } catch (Exception e) {
            MockAgent.log("HTTP rule refresh failed: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ matching

    /** True when at least one rule could match only after inspecting the request body. */
    public static boolean needsBody(String method, URI uri, Map<String, List<String>> headers) {
        for (AgentHttpRule rule : rules) {
            if (!nonBodyMatches(rule, method, uri, headers)) {
                continue;
            }
            if (bodyType(rule) != BodyType.NONE || hasMatchBody(rule)
                    || MatchConditionMatcher.needsBody(rule.getMatchConditions())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the first rule (in platform specificity order) that matches, or null.
     * {@code body} may be null when callers skipped the body; only NONE-body rules can match then.
     */
    public static AgentHttpRule match(String method, URI uri, Map<String, List<String>> headers,
                                      byte[] body) {
        for (AgentHttpRule rule : rules) {
            if (!nonBodyMatches(rule, method, uri, headers)) {
                continue;
            }
            if (bodyMatches(rule, body)) {
                return rule;
            }
        }
        return null;
    }

    /** Cheap pre-check used before wrapping a client request: host and method only. */
    public static boolean hasTarget(String method, URI uri) {
        for (AgentHttpRule rule : rules) {
            if (hostMatches(rule.getTargetHost(), uri)
                    && methodMatches(rule.getMethod(), method)) {
                return true;
            }
        }
        return false;
    }

    private static boolean nonBodyMatches(AgentHttpRule rule, String method, URI uri,
                                          Map<String, List<String>> headers) {
        return hostMatches(rule.getTargetHost(), uri)
                && methodMatches(rule.getMethod(), method)
                && pathMatches(rule.getPath(), uri.getPath() == null ? "/" : uri.getPath())
                && headersMatch(rule.getMatchHeaders(), headers)
                && queryMatch(rule.getMatchQuery(), uri.getRawQuery())
                && headerQueryConditionsMatch(rule, headers, uri.getRawQuery());
    }

    static boolean hostMatches(String pattern, URI uri) {
        if (pattern == null || uri.getHost() == null) {
            return false;
        }
        String rule = pattern.trim().toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (rule.startsWith("*.")) {
            String suffix = rule;
            Integer rulePort = null;
            int colon = rule.lastIndexOf(':');
            if (colon > 0) {
                try {
                    rulePort = Integer.parseInt(rule.substring(colon + 1));
                } catch (NumberFormatException e) {
                    return false;
                }
                suffix = rule.substring(0, colon);
            }
            if (!host.endsWith(suffix.substring(1)) || host.length() <= suffix.length() - 1) {
                return false;
            }
            return rulePort == null || effectivePort(uri) == rulePort;
        }
        if (rule.startsWith("[")) {
            // Java's URI.getHost() keeps the brackets for IPv6, e.g. [::1].
            int close = rule.indexOf(']');
            if (close < 0) {
                return false;
            }
            String ruleHost = rule.substring(0, close + 1);
            String suffix = rule.substring(close + 1);
            if (suffix.isEmpty()) {
                return ruleHost.equals(host);
            }
            if (!suffix.startsWith(":")) {
                return false;
            }
            try {
                int rulePort = Integer.parseInt(suffix.substring(1));
                return ruleHost.equals(host) && effectivePort(uri) == rulePort;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        int colon = rule.lastIndexOf(':');
        if (colon > 0 && rule.indexOf(':') == colon) {
            String ruleHost = rule.substring(0, colon);
            int rulePort;
            try {
                rulePort = Integer.parseInt(rule.substring(colon + 1));
            } catch (NumberFormatException e) {
                return false;
            }
            return ruleHost.equals(host) && effectivePort(uri) == rulePort;
        }
        return rule.equals(host);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static boolean methodMatches(String ruleMethod, String method) {
        return ruleMethod == null || ruleMethod.isBlank()
                || "ANY".equalsIgnoreCase(ruleMethod)
                || ruleMethod.equalsIgnoreCase(method);
    }

    /** Same segment semantics as the platform: exact, {@code *}, {@code **}, {@code {var}}. */
    static boolean pathMatches(String pattern, String path) {
        if (pattern == null) {
            return false;
        }
        String normalized = pattern.endsWith("/") && pattern.length() > 1
                ? pattern.substring(0, pattern.length() - 1) : pattern;
        if (normalized.equals(path)) {
            return true;
        }
        String[] patternSegments = normalized.split("/", -1);
        String[] pathSegments = path.split("/", -1);
        return matchSegments(patternSegments, 0, pathSegments, 0);
    }

    private static boolean matchSegments(String[] pattern, int pi, String[] path, int si) {
        if (pi == pattern.length) {
            return si == path.length;
        }
        String segment = pattern[pi];
        if ("**".equals(segment)) {
            for (int skip = si; skip <= path.length; skip++) {
                if (matchSegments(pattern, pi + 1, path, skip)) {
                    return true;
                }
            }
            return false;
        }
        if (si >= path.length) {
            return false;
        }
        boolean matches = (segment.startsWith("{") && segment.endsWith("}"))
                || "*".equals(segment)
                || segment.equals(path[si]);
        return matches && matchSegments(pattern, pi + 1, path, si + 1);
    }

    private static boolean headersMatch(Map<String, String> expected, Map<String, List<String>> actual) {
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            List<String> values = headerValues(actual, entry.getKey());
            if (values == null) {
                return false;
            }
            if ("*".equals(entry.getValue())) {
                continue;
            }
            String needle = entry.getValue() == null ? "" : entry.getValue().toLowerCase(Locale.ROOT);
            boolean any = false;
            for (String value : values) {
                if (value != null && value.toLowerCase(Locale.ROOT).contains(needle)) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
        }
        return true;
    }

    private static List<String> headerValues(Map<String, List<String>> headers, String name) {
        if (headers == null || name == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean queryMatch(Map<String, String> expected, String rawQuery) {
        if (expected == null || expected.isEmpty()) {
            return true;
        }
        Map<String, List<String>> query = parseQuery(rawQuery);
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            List<String> values = query.get(entry.getKey());
            if (values == null) {
                return false;
            }
            if ("*".equals(entry.getValue())) {
                continue;
            }
            boolean any = false;
            for (String value : values) {
                if (value != null && value.equalsIgnoreCase(entry.getValue())) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
        }
        return true;
    }

    static Map<String, List<String>> parseQuery(String rawQuery) {
        Map<String, List<String>> query = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return query;
        }
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = decode(eq < 0 ? pair : pair.substring(0, eq));
            String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
            query.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
        }
        return query;
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private enum BodyType {
        NONE, EXACT, CONTAINS, JSON
    }

    private static BodyType bodyType(AgentHttpRule rule) {
        String type = rule.getBodyMatchType();
        if (type == null || type.isBlank()) {
            return BodyType.NONE;
        }
        return switch (type.trim().toUpperCase(Locale.ROOT)) {
            case "EXACT" -> BodyType.EXACT;
            case "CONTAINS" -> BodyType.CONTAINS;
            case "JSON" -> BodyType.JSON;
            default -> BodyType.NONE;
        };
    }

    private static boolean bodyMatches(AgentHttpRule rule, byte[] body) {
        BodyType type = bodyType(rule);
        List<AgentHttpRule.BodyCondition> conditions = rule.getMatchBody();
        boolean hasConditions = conditions != null && !conditions.isEmpty();
        boolean needsBodyConditions = MatchConditionMatcher.needsBody(rule.getMatchConditions());
        if (type == BodyType.NONE && !hasConditions && !needsBodyConditions) {
            return true;
        }
        if (body == null) {
            return false;
        }
        String text = new String(body, StandardCharsets.UTF_8);
        boolean legacyMatched = switch (type) {
            case EXACT -> rule.getBodyMatchValue() != null && rule.getBodyMatchValue().equals(text);
            case CONTAINS -> rule.getBodyMatchValue() != null && !rule.getBodyMatchValue().isEmpty()
                    && text.contains(rule.getBodyMatchValue());
            case JSON -> rule.getBodyMatchValue() != null && jsonSubset(rule.getBodyMatchValue(), text);
            case NONE -> true;
        };
        if (!legacyMatched) {
            return false;
        }
        if (!hasConditions && !needsBodyConditions) {
            return true;
        }
        try {
            JsonNode actual = MAPPER.readTree(text);
            return (!hasConditions || conditionsMatch(conditions, actual))
                    && bodyConditionsMatch(rule, actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean bodyConditionsMatch(AgentHttpRule rule, JsonNode body) {
        List<AgentHttpRule.MatchCondition> conditions = rule.getMatchConditions();
        if (conditions == null || conditions.isEmpty()
                || !MatchConditionMatcher.needsBody(conditions)) {
            return true;
        }
        List<AgentHttpRule.MatchCondition> bodyOnly = new ArrayList<>();
        for (AgentHttpRule.MatchCondition condition : conditions) {
            if (condition != null && "BODY".equalsIgnoreCase(condition.getSource())) {
                bodyOnly.add(condition);
            }
        }
        return MatchConditionMatcher.matches(bodyOnly, Map.of(), Map.of(), body);
    }

    private static boolean headerQueryConditionsMatch(AgentHttpRule rule,
                                                      Map<String, List<String>> headers,
                                                      String rawQuery) {
        List<AgentHttpRule.MatchCondition> conditions = rule.getMatchConditions();
        if (conditions == null || conditions.isEmpty()) {
            return true;
        }
        List<AgentHttpRule.MatchCondition> withoutBody = new ArrayList<>();
        for (AgentHttpRule.MatchCondition condition : conditions) {
            if (condition != null && !"BODY".equalsIgnoreCase(condition.getSource())) {
                withoutBody.add(condition);
            }
        }
        if (withoutBody.isEmpty()) {
            return true;
        }
        return MatchConditionMatcher.matches(withoutBody, headers, parseQuery(rawQuery), null);
    }

    private static boolean hasMatchBody(AgentHttpRule rule) {
        return rule.getMatchBody() != null && !rule.getMatchBody().isEmpty();
    }

    /** Mirrors BodyConditionMatcher: every condition must pass; missing fields fail except exists=false. */
    private static boolean conditionsMatch(List<AgentHttpRule.BodyCondition> conditions, JsonNode body) {
        for (AgentHttpRule.BodyCondition condition : conditions) {
            if (condition == null || condition.getPath() == null || condition.getOperator() == null) {
                return false;
            }
            String operator = condition.getOperator().trim().toLowerCase(Locale.ROOT)
                    .replace("-", "").replace("_", "");
            JsonNode expected = condition.getValue();
            JsonNode actual = readPath(body, condition.getPath());
            switch (operator) {
                case "exists" -> {
                    boolean shouldExist = expected == null || expected.isNull() || expected.asBoolean(true);
                    if ((actual != null) != shouldExist) {
                        return false;
                    }
                }
                default -> {
                    if (actual == null) {
                        return false;
                    }
                    switch (operator) {
                        case "equals" -> {
                            if (!scalarEquals(expected, actual)) {
                                return false;
                            }
                        }
                        case "notequals" -> {
                            if (scalarEquals(expected, actual)) {
                                return false;
                            }
                        }
                        case "gt", "gte", "lt", "lte" -> {
                            BigDecimal left = decimalValue(actual);
                            BigDecimal right = decimalValue(expected);
                            if (left == null || right == null) {
                                return false;
                            }
                            int compare = left.compareTo(right);
                            boolean matched = switch (operator) {
                                case "gt" -> compare > 0;
                                case "gte" -> compare >= 0;
                                case "lt" -> compare < 0;
                                default -> compare <= 0;
                            };
                            if (!matched) {
                                return false;
                            }
                        }
                        case "regex" -> {
                            if (expected == null || !expected.isTextual() || !actual.isValueNode()
                                    || actual.isNull()) {
                                return false;
                            }
                            try {
                                if (!actual.asText().matches(expected.asText())) {
                                    return false;
                                }
                            } catch (RuntimeException e) {
                                return false;
                            }
                        }
                        default -> {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static JsonNode readPath(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return null;
        }
        String probe = path.trim();
        if (probe.startsWith("$")) {
            probe = probe.substring(1);
        }
        if (probe.startsWith(".")) {
            probe = probe.substring(1);
        }
        JsonNode node = root;
        int i = 0;
        while (i < probe.length() && node != null) {
            char c = probe.charAt(i);
            if (c == '.') {
                i++;
                continue;
            }
            if (c == '[') {
                int close = probe.indexOf(']', i + 1);
                if (close < 0) {
                    return null;
                }
                String index = probe.substring(i + 1, close).trim();
                if (!index.matches("\\d+")) {
                    return null;
                }
                int position = Integer.parseInt(index);
                if (!node.isArray() || position >= node.size()) {
                    return null;
                }
                node = node.get(position);
                i = close + 1;
                continue;
            }
            int next = i;
            while (next < probe.length() && probe.charAt(next) != '.'
                    && probe.charAt(next) != '[' && probe.charAt(next) != ']') {
                next++;
            }
            String field = probe.substring(i, next);
            if (field.isEmpty() || !node.isObject()) {
                return null;
            }
            node = node.get(field);
            i = next;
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

    private static boolean jsonSubset(String expectedJson, String actualJson) {
        try {
            JsonNode expected = MAPPER.readTree(expectedJson);
            JsonNode actual = MAPPER.readTree(actualJson);
            return jsonSubset(expected, actual);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean jsonSubset(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isObject()) {
            if (!actual.isObject()) {
                return false;
            }
            var fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                JsonNode actualField = actual.get(field.getKey());
                if (actualField == null || !jsonSubset(field.getValue(), actualField)) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (!actual.isArray() || expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!jsonSubset(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        return expected.equals(actual);
    }

    // ------------------------------------------------------------------ ordering

    private static final Comparator<AgentHttpRule> ORDER = Comparator
            .comparingInt((AgentHttpRule rule) -> rule.getPriority() == null ? 0 : rule.getPriority())
            .reversed()
            .thenComparing(Comparator.comparingInt((AgentHttpRule rule) ->
                    bodyType(rule) == BodyType.NONE ? 0 : 1).reversed())
            .thenComparing(Comparator.comparingInt(HttpRuleRegistry::conditionCount).reversed())
            .thenComparing(Comparator.comparingInt(HttpRuleRegistry::literalSegments).reversed())
            .thenComparingInt(HttpRuleRegistry::wildcardSegments)
            .thenComparing(rule -> rule.getRuleId(), Comparator.nullsLast(Long::compareTo));

    private static int conditionCount(AgentHttpRule rule) {
        return (rule.getMatchHeaders() == null ? 0 : rule.getMatchHeaders().size())
                + (rule.getMatchQuery() == null ? 0 : rule.getMatchQuery().size())
                + (rule.getMatchConditions() == null ? 0 : rule.getMatchConditions().size());
    }

    private static int literalSegments(AgentHttpRule rule) {
        int literal = 0;
        for (String segment : String.valueOf(rule.getPath()).split("/", -1)) {
            if (!segment.isEmpty() && !isWildcardSegment(segment)) {
                literal++;
            }
        }
        return literal;
    }

    private static int wildcardSegments(AgentHttpRule rule) {
        int wildcard = 0;
        for (String segment : String.valueOf(rule.getPath()).split("/", -1)) {
            if (isWildcardSegment(segment)) {
                wildcard++;
            }
        }
        return wildcard;
    }

    private static boolean isWildcardSegment(String segment) {
        return "*".equals(segment) || "**".equals(segment)
                || (segment.startsWith("{") && segment.endsWith("}"));
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
