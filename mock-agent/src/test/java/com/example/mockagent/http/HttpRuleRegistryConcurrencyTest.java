package com.example.mockagent.http;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A refresh publishes one immutable snapshot. Readers must always see either the old or the new
 * complete set, never a partially populated list or a rule borrowed from the other set.
 */
class HttpRuleRegistryConcurrencyTest {

    private static final int READERS = 6;
    private static final long RUN_MILLIS = 750L;

    @AfterEach
    void tearDown() {
        HttpRuleRegistry.clear();
    }

    @Test
    void concurrentRefreshNeverExposesAPartialOrMixedRuleSet() throws Exception {
        List<AgentHttpRule> setA = snapshot("A", 1L);
        List<AgentHttpRule> setB = snapshot("B", 2L);
        HttpRuleRegistry.setRules(setA);

        URI uri = URI.create("http://127.0.0.1:18080/api/stable");
        Map<String, List<String>> headers = Map.of();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong matches = new AtomicLong();
        CountDownLatch ready = new CountDownLatch(READERS);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService pool = Executors.newFixedThreadPool(READERS + 1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < READERS; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    while (running.get()) {
                        AgentHttpRule matched = HttpRuleRegistry.match("GET", uri, headers, null);
                        assertThat(matched).as("a published snapshot always has the stable rule")
                                .isNotNull();
                        assertThat(matched.getRuleId()).isIn(1L, 2L);
                        if (matched.getRuleId() == 1L) {
                            assertThat(matched.getName()).isEqualTo("A");
                        } else {
                            assertThat(matched.getName()).isEqualTo("B");
                        }
                        List<AgentHttpRule> visible = HttpRuleRegistry.getRules();
                        assertThat(visible).hasSize(setA.size());
                        assertThat(visible).allMatch(rule -> rule.getName().startsWith("A")
                                || rule.getName().startsWith("B"));
                        assertThat(visible.stream().allMatch(rule -> rule.getName().startsWith("A"))
                                || visible.stream().allMatch(rule -> rule.getName().startsWith("B")))
                                .as("a visible snapshot never mixes rules from two publications")
                                .isTrue();
                        matches.incrementAndGet();
                    }
                    return null;
                }));
            }

            Future<?> writer = pool.submit(() -> {
                ready.countDown();
                start.await();
                long swaps = 0;
                while (running.get()) {
                    HttpRuleRegistry.setRules((swaps++ & 1L) == 0 ? setA : setB);
                }
                assertThat(swaps).isGreaterThan(0);
                return null;
            });
            futures.add(writer);

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            Thread.sleep(RUN_MILLIS);
            running.set(false);
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            running.set(false);
            pool.shutdownNow();
        }

        assertThat(matches.get()).isGreaterThan(0);
        assertThat(HttpRuleRegistry.getRules()).hasSize(setA.size());
    }

    @Test
    void mutatingTheSourceListAfterSetDoesNotChangeThePublishedSnapshot() {
        List<AgentHttpRule> source = new ArrayList<>(snapshot("A", 1L));
        HttpRuleRegistry.setRules(source);

        source.clear();
        source.add(rule(99L, "mutated", "/api/other"));

        assertThat(HttpRuleRegistry.getRules()).hasSize(snapshot("A", 1L).size());
        assertThat(HttpRuleRegistry.getRules()).allMatch(rule -> rule.getName().startsWith("A"));
        assertThat(HttpRuleRegistry.match("GET", URI.create("http://127.0.0.1:18080/api/stable"),
                Map.of(), null)).isNotNull();
        assertThat(HttpRuleRegistry.match("GET", URI.create("http://127.0.0.1:18080/api/other"),
                Map.of(), null)).isNull();
    }

    private static List<AgentHttpRule> snapshot(String name, long id) {
        List<AgentHttpRule> rules = new ArrayList<>();
        // Filler rules make a partial publication visible as a missing stable rule.
        for (int i = 0; i < 100; i++) {
            rules.add(rule((id * 1000) + i, name + "-filler-" + i, "/api/filler/" + i));
        }
        rules.add(rule(id, name, "/api/stable"));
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
