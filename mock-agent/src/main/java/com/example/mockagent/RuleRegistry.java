package com.example.mockagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Holds the rules pulled from the platform and performs matching / JSON conversion.
 */
public final class RuleRegistry {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final Map<String, Pattern> PATTERN_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_MISS_REPORT = new ConcurrentHashMap<>();
    private static final long MISS_REPORT_INTERVAL_MS = 5000L;

    private static volatile List<MethodRule> rules = List.of();
    private static volatile AgentConfig config = AgentConfig.parse(null, Map.of());

    private RuleRegistry() {
    }

    public static void configure(AgentConfig agentConfig) {
        config = agentConfig;
    }

    public static void setRules(List<MethodRule> newRules) {
        rules = List.copyOf(newRules);
    }

    public static List<MethodRule> getRules() {
        return rules;
    }

    public static Set<String> classNames() {
        Set<String> names = new LinkedHashSet<>();
        for (MethodRule rule : rules) {
            if (rule.getClassName() != null) {
                names.add(rule.getClassName());
            }
        }
        return names;
    }

    public static Set<String> methodNames(String className) {
        Set<String> names = new LinkedHashSet<>();
        for (MethodRule rule : rules) {
            if (className.equals(rule.getClassName()) && rule.getMethodName() != null) {
                names.add(rule.getMethodName());
            }
        }
        return names;
    }

    public static List<MethodRule> fetchRules(AgentConfig agentConfig) throws Exception {
        return fetchResult(agentConfig).rules();
    }

    /** One fetch result: the parsed rules plus the platform's production verdict. */
    record FetchResult(List<MethodRule> rules, boolean allowed, String reason) {
    }

    static FetchResult fetchResult(AgentConfig agentConfig) throws Exception {
        String url = rulesUrl(agentConfig);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(3))
                .GET();
        HttpResponse<String> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("platform returned HTTP " + response.statusCode());
        }
        String allowedHeader = response.headers().firstValue("X-Mock-Allowed").orElse(null);
        boolean allowed = allowedHeader == null
                ? !agentConfig.isProductionEnvironment()
                : Boolean.parseBoolean(allowedHeader.trim());
        String reason = response.headers().firstValue("X-Mock-Reason").orElse(null);
        List<MethodRule> parsed = MAPPER.readValue(response.body(), new TypeReference<List<MethodRule>>() {
        });
        return new FetchResult(parsed == null ? List.of() : parsed, allowed, reason);
    }

    /** Builds the rule-fetch URL; the configured environment is always the target environment. */
    static String rulesUrl(AgentConfig agentConfig) {
        String url = agentConfig.getServer() + "/api/agent/rules?projectCode="
                + URLEncoder.encode(agentConfig.getProjectCode(), StandardCharsets.UTF_8);
        if (agentConfig.getEnvironment() != null && !agentConfig.getEnvironment().isBlank()) {
            url += "&environment="
                    + URLEncoder.encode(agentConfig.getEnvironment().trim(), StandardCharsets.UTF_8);
        }
        // The platform uses this stable id (plus the TCP peer address) to deliver targeted rules.
        url += "&agentId="
                + URLEncoder.encode(agentConfig.getLogicalAgentId(), StandardCharsets.UTF_8);
        return url;
    }

    public static void loadWithRetry(AgentConfig agentConfig) {
        configure(agentConfig);
        int attempts = 10;
        for (int i = 1; i <= attempts; i++) {
            try {
                FetchResult result = fetchResult(agentConfig);
                // Do not load rule classes here: validation happens after instrumentation is
                // installed, otherwise target classes are loaded before the agent can weave them.
                apply(result);
                AgentStatusReporter.recordRefresh(rules, List.of());
                MockAgent.log("loaded " + rules.size() + " method rule(s) from " + agentConfig.getServer());
                return;
            } catch (Exception e) {
                MockAgent.log("rule fetch attempt " + i + "/" + attempts + " failed: " + e.getMessage());
                if (i < attempts) {
                    sleep(1000);
                }
            }
        }
        MockAgent.log("could not load rules, agent will only pass through calls");
    }

    /**
     * Applies a fetch result, including the production verdict: when the platform forbids mocking
     * the cache is dropped and the gate stops every method mock, even stale woven classes.
     */
    static void apply(FetchResult result) {
        if (!result.allowed()) {
            setRules(List.of());
            MockGate.methodVerdict(false, result.reason());
            MockAgent.log("method mocking disabled for this environment"
                    + (result.reason() == null ? "" : " (" + result.reason() + ")")
                    + "; cached method rules cleared");
            return;
        }
        setRules(result.rules());
        MockGate.methodVerdict(true, null);
    }

    /**
     * Replaces the active rules, validates class/method existence against this JVM's classpath,
     * and triggers an immediate heartbeat so the platform sees both the rule count and each
     * rule's validation result without waiting for the next heartbeat period.
     */
    private static void applyFetchedRules(FetchResult fetched) {
        apply(fetched);
        validateAndReport();
    }

    /**
     * Loads target classes for validation. This must only run after AgentBuilder has been
     * installed, otherwise validation itself would load classes before they can be woven.
     */
    public static void validateAndReport() {
        List<MethodRule> current = rules;
        AgentStatusReporter.recordRefresh(current, RuleValidator.validate(current));
    }

    public static void startRefreshThread() {
        int interval = config.getRefreshSeconds();
        if (interval <= 0) {
            return;
        }
        Thread thread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                sleep(interval * 1000L);
                try {
                    applyFetchedRules(fetchResult(config));
                } catch (Exception e) {
                    MockAgent.log("rule refresh failed: " + e.getMessage());
                }
                com.example.mockagent.http.HttpRuleRegistry.refresh(config);
            }
        }, "mock-agent-refresh");
        thread.setDaemon(true);
        thread.start();
    }

    /** Result of matching one intercepted call, including why nothing matched. */
    public record MatchOutcome(MethodRule rule, String missReason) {
        static MatchOutcome hit(MethodRule rule) {
            return new MatchOutcome(rule, null);
        }

        static MatchOutcome miss(String reason) {
            return new MatchOutcome(null, reason);
        }
    }

    public static MethodRule match(Method method, Object[] args) {
        return matchOutcome(method, args).rule();
    }

    public static MatchOutcome matchOutcome(Method method, Object[] args) {
        String className = method.getDeclaringClass().getName();
        String methodName = method.getName();
        String argsText = argsText(args);
        boolean candidate = false;
        for (MethodRule rule : rules) {
            if (!className.equals(rule.getClassName()) || !methodName.equals(rule.getMethodName())) {
                continue;
            }
            candidate = true;
            if (rule.getParamTypes() != null && !rule.getParamTypes().isBlank()
                    && !rule.getParamTypes().equals(parameterTypes(method))) {
                continue;
            }
            String matchType = rule.getArgMatchType() == null ? "NONE" : rule.getArgMatchType().toUpperCase();
            String expected = rule.getArgMatchValue();
            boolean matched = switch (matchType) {
                case "NONE" -> true;
                case "EQUALS" -> expected != null && argsText.equals(expected);
                case "CONTAINS" -> expected != null && argsText.contains(expected);
                case "REGEX" -> expected != null && pattern(expected).matcher(argsText).find();
                default -> false;
            };
            if (matched) {
                return MatchOutcome.hit(rule);
            }
        }
        return MatchOutcome.miss(candidate ? "ARGS_MISMATCH" : "NO_RULE");
    }

    public static String parameterTypes(Method method) {
        StringBuilder builder = new StringBuilder();
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(types[i].getTypeName());
        }
        return builder.toString();
    }

    public static String argsText(Object[] args) {
        if (args == null || args.length == 0) {
            return "";
        }
        if (args.length == 1) {
            return String.valueOf(args[0]);
        }
        try {
            return MAPPER.writeValueAsString(args);
        } catch (Exception e) {
            return Arrays.toString(args);
        }
    }

    public static Object convert(String json, Class<?> returnType) throws Exception {
        if (returnType == void.class || returnType == Void.class) {
            return null;
        }
        if (returnType == String.class) {
            JsonNode node = MAPPER.readTree(json);
            return node.isTextual() ? node.asText() : json;
        }
        return MAPPER.readValue(json, returnType);
    }

    public static void reportHit(MethodRule rule, Method method, Object[] args, Object result, long durationMs) {
        Map<String, Object> payload = basePayload(method, args);
        payload.put("ruleId", rule.getRuleId());
        payload.put("ruleName", rule.getName());
        payload.put("returned", rule.getReturnJson());
        payload.put("matched", true);
        payload.put("missReason", null);
        payload.put("durationMs", durationMs);
        post(payload, "hit");
    }

    /**
     * Reports a call that was passed through to the real method. Throttled to one report per
     * method+reason every 5 seconds so a hot pass-through path cannot flood the platform log.
     */
    public static void reportMiss(Method method, Object[] args, MethodRule rule,
                                  String missReason, long durationMs) {
        String key = method.getDeclaringClass().getName() + "#" + method.getName() + "|" + missReason;
        if (!shouldReportMiss(key)) {
            return;
        }
        Map<String, Object> payload = basePayload(method, args);
        payload.put("ruleId", rule == null ? null : rule.getRuleId());
        payload.put("ruleName", rule == null ? null : rule.getName());
        payload.put("returned", null);
        payload.put("matched", false);
        payload.put("missReason", missReason);
        payload.put("durationMs", durationMs);
        post(payload, "miss(" + missReason + ")");
    }

    private static Map<String, Object> basePayload(Method method, Object[] args) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("projectCode", config.getProjectCode());
        payload.put("environment", config.getEnvironment());
        payload.put("className", method.getDeclaringClass().getName());
        payload.put("methodName", method.getName());
        payload.put("args", argsText(args));
        return payload;
    }

    private static void post(Map<String, Object> payload, String description) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(
                            URI.create(config.getServer() + "/api/agent/hits"))
                    .timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json");
            HttpRequest request = builder
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                    .build();
            CLIENT.send(request, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            MockAgent.log("unable to report " + description + ": " + e.getMessage());
        }
    }

    private static boolean shouldReportMiss(String key) {
        long now = System.currentTimeMillis();
        Long previous = LAST_MISS_REPORT.get(key);
        if (previous != null && now - previous < MISS_REPORT_INTERVAL_MS) {
            return false;
        }
        LAST_MISS_REPORT.put(key, now);
        if (LAST_MISS_REPORT.size() > 512) {
            LAST_MISS_REPORT.clear();
        }
        return true;
    }

    private static Pattern pattern(String regex) {
        return PATTERN_CACHE.computeIfAbsent(regex, value -> {
            try {
                return Pattern.compile(value);
            } catch (PatternSyntaxException e) {
                return Pattern.compile("\\A\\z");
            }
        });
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
