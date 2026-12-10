package com.example.mockagent.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Matcher benchmark with a realistic rule count. The last rule is the only one that matches, so
 * the measurement is the worst case: all 1000 rules are inspected on every call.
 *
 * <p>This is a guardrail, not a JMH benchmark. It catches accidental per-request sorting or
 * O(n^2) work; the printed p50/p95 values are recorded in the build log for comparison.</p>
 */
class HttpRuleRegistryPerformanceTest {

    private static final int RULE_COUNT = 1000;
    private static final int WARMUP_ITERATIONS = 5_000;
    private static final int MEASURED_ITERATIONS = 20_000;
    private static final long BUDGET_NANOS = 5_000_000L;

    @AfterEach
    void tearDown() {
        HttpRuleRegistry.clear();
    }

    @Test
    void matchesTheLastOfOneThousandRulesWithinFiveMilliseconds() {
        HttpRuleRegistry.setRules(benchmarkRules());
        URI uri = URI.create("http://127.0.0.1:18080/api/bench/target");
        Map<String, List<String>> headers = Map.of();

        for (int i = 0; i < WARMUP_ITERATIONS; i++) {
            assertThat(HttpRuleRegistry.match("GET", uri, headers, null)).isNotNull();
        }

        long[] samples = new long[MEASURED_ITERATIONS];
        for (int i = 0; i < MEASURED_ITERATIONS; i++) {
            long start = System.nanoTime();
            AgentHttpRule matched = HttpRuleRegistry.match("GET", uri, headers, null);
            samples[i] = System.nanoTime() - start;
            if (matched == null || matched.getRuleId() != 2000L) {
                throw new AssertionError("unexpected match: " + matched);
            }
        }
        Arrays.sort(samples);
        long p50 = samples[(int) (MEASURED_ITERATIONS * 0.50)];
        long p95 = samples[(int) (MEASURED_ITERATIONS * 0.95)];
        long p99 = samples[(int) (MEASURED_ITERATIONS * 0.99)];

        System.out.printf(
                "[http-match-benchmark] rules=%d iterations=%d p50=%.3fms p95=%.3fms p99=%.3fms%n",
                RULE_COUNT + 1, MEASURED_ITERATIONS, p50 / 1_000_000.0,
                p95 / 1_000_000.0, p99 / 1_000_000.0);

        assertThat(p95).isLessThan(BUDGET_NANOS);
    }

    private static List<AgentHttpRule> benchmarkRules() {
        List<AgentHttpRule> rules = new ArrayList<>(RULE_COUNT + 1);
        for (int i = 0; i < RULE_COUNT; i++) {
            rules.add(rule((long) i + 1, "bench-" + i, "/api/bench/" + i));
        }
        // Sorted by ruleId last within the same specificity bucket.
        rules.add(rule(2000L, "target", "/api/bench/target"));
        return rules;
    }

    private static AgentHttpRule rule(long id, String name, String path) {
        AgentHttpRule rule = new AgentHttpRule();
        rule.setRuleId(id);
        rule.setName(name);
        rule.setTargetHost("127.0.0.1:18080");
        rule.setPath(path);
        rule.setMethod("GET");
        rule.setMatchHeaders(Map.of());
        rule.setMatchQuery(Map.of());
        rule.setBodyMatchType("NONE");
        rule.setPriority(0);
        return rule;
    }
}
