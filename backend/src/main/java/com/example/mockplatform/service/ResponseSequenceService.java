package com.example.mockplatform.service;

import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.random.RandomGenerator;

/**
 * In-memory, per rule+environment call counter for stateful responses.
 *
 * <p>Deliberately not persisted: restarting the application restarts every sequence, and two
 * instances keep independent counters. TTL and the reset endpoint bound stale state. No lock or
 * allocation happens for rules without a sequence.</p>
 */
@Service
public class ResponseSequenceService {

    public static final String STEP_HEADER = "X-Mock-Sequence-Step";
    public static final String TOTAL_HEADER = "X-Mock-Sequence-Total";
    public static final String CALLS_HEADER = "X-Mock-Sequence-Calls";
    public static final String MODE_HEADER = "X-Mock-Sequence-Mode";

    private static final int DEFAULT_TTL_SECONDS = 24 * 3600;
    private static final int DEFAULT_MAX_COUNTERS = 10_000;

    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<>();
    private final AtomicLong nextTrim = new AtomicLong(0);
    private final long ttlMillis;
    private final int maxCounters;
    private final RandomGenerator random;

    @Autowired
    public ResponseSequenceService(
            @Value("${mock.http.sequence.ttl-seconds:" + DEFAULT_TTL_SECONDS + "}") long ttlSeconds,
            @Value("${mock.http.sequence.max-counters:" + DEFAULT_MAX_COUNTERS + "}") int maxCounters) {
        this(Duration.ofSeconds(Math.max(1, ttlSeconds)), maxCounters);
    }

    /** Test seam: allows millisecond TTLs without sleeping for a full second. */
    ResponseSequenceService(Duration ttl, int maxCounters) {
        this(ttl, maxCounters, ThreadLocalRandom.current());
    }

    /** Test seam: deterministic weighted picks without touching thread-local entropy. */
    ResponseSequenceService(Duration ttl, int maxCounters, RandomGenerator random) {
        this.ttlMillis = Math.max(1, ttl.toMillis());
        this.maxCounters = Math.max(1, maxCounters);
        this.random = random;
    }

    /**
     * Reserves the next response for one matched call. Returns null when the rule has no usable
     * sequence, which keeps the legacy path completely unchanged.
     */
    public Selection select(HttpMockRule rule) {
        if (rule == null) {
            return null;
        }
        ResponseSequence sequence = usableSequence(rule);
        if (sequence == null) {
            return null;
        }
        List<ResponseStep> steps = sequence.steps();
        int size = steps.size();
        long now = System.currentTimeMillis();
        Counter counter = counters.computeIfAbsent(key(rule), ignored -> new Counter(sequence, now));
        Selection selected;
        synchronized (counter.lock) {
            if (!counter.sequence.equals(sequence) || expired(counter, now)) {
                counter.sequence = sequence;
                counter.calls = 0L;
            }
            long zeroBased = counter.calls;
            int index;
            if (ResponseSequence.MODE_RANDOM.equals(sequence.mode())) {
                index = weightedIndex(steps);
            } else if (ResponseSequence.MODE_LOOP.equals(sequence.mode())) {
                index = (int) (zeroBased % size);
            } else {
                index = (int) Math.min(zeroBased, size - 1L);
            }
            long callNumber = zeroBased == Long.MAX_VALUE ? Long.MAX_VALUE : zeroBased + 1;
            if (counter.calls < Long.MAX_VALUE) {
                counter.calls++;
            }
            counter.lastAccess = now;
            selected = new Selection(steps.get(index), index + 1, size, callNumber, sequence.mode());
        }
        // Sweeping must not run while holding a counter lock: trim() takes other counter locks.
        maybeTrim(now);
        return selected;
    }

    /** Current counter without advancing it. Safe to poll from the editor. */
    public Map<String, Object> state(HttpMockRule rule) {
        Map<String, Object> state = new LinkedHashMap<>();
        ResponseSequence sequence = usableSequence(rule);
        if (sequence == null) {
            state.put("configured", false);
            return state;
        }
        int size = sequence.steps().size();
        long now = System.currentTimeMillis();
        Counter counter = counters.get(key(rule));
        long calls = 0L;
        Long lastAccessAt = null;
        if (counter != null) {
            synchronized (counter.lock) {
                if (counter.sequence.equals(sequence) && !expired(counter, now)) {
                    calls = counter.calls;
                    lastAccessAt = counter.lastAccess;
                }
            }
        }
        state.put("configured", true);
        state.put("mode", sequence.mode());
        state.put("steps", size);
        state.put("calls", calls);
        if (ResponseSequence.MODE_RANDOM.equals(sequence.mode())) {
            // Random mode has no "next" step; report each step's effective weight instead.
            List<Integer> weights = new ArrayList<>(size);
            for (ResponseStep step : sequence.steps()) {
                weights.add(ResponseSequenceSupport.weightOf(step));
            }
            state.put("weights", List.copyOf(weights));
        } else {
            long nextStep = ResponseSequence.MODE_LOOP.equals(sequence.mode())
                    ? (calls % size) + 1
                    : (calls >= size ? size : calls + 1);
            state.put("nextStep", nextStep);
        }
        state.put("ttlSeconds", ttlMillis / 1000);
        state.put("persistent", false);
        if (lastAccessAt != null) {
            state.put("lastAccessAt", Instant.ofEpochMilli(lastAccessAt).toString());
            state.put("expiresAt",
                    Instant.ofEpochMilli(lastAccessAt + ttlMillis).toString());
        }
        return state;
    }

    /** Clears the counter for this rule; the sequence configuration itself is untouched. */
    public Map<String, Object> reset(HttpMockRule rule) {
        if (rule != null) {
            counters.remove(key(rule));
        }
        return state(rule);
    }

    /** Drops idle counters so a long-running instance cannot grow without bound. */
    @Scheduled(initialDelay = 120_000, fixedDelay = 600_000)
    public void purgeExpired() {
        trim(System.currentTimeMillis());
    }

    private int weightedIndex(List<ResponseStep> steps) {
        int totalWeight = 0;
        for (ResponseStep step : steps) {
            totalWeight += ResponseSequenceSupport.weightOf(step);
        }
        int roll = random.nextInt(totalWeight);
        int cursor = 0;
        for (int index = 0; index < steps.size(); index++) {
            cursor += ResponseSequenceSupport.weightOf(steps.get(index));
            if (roll < cursor) {
                return index;
            }
        }
        return steps.size() - 1;
    }

    private ResponseSequence usableSequence(HttpMockRule rule) {
        ResponseSequence sequence = rule.getResponseSequence();
        if (sequence == null || sequence.steps() == null || sequence.steps().isEmpty()) {
            return null;
        }
        try {
            return ResponseSequenceSupport.normalize(sequence);
        } catch (IllegalArgumentException e) {
            // Rows written by hand/older versions must never break traffic; fall back to the rule.
            return null;
        }
    }

    private boolean expired(Counter counter, long now) {
        return now - counter.lastAccess > ttlMillis;
    }

    /** Counter sweeps are throttled; the common request path only touches its own counter. */
    private void maybeTrim(long now) {
        long scheduled = nextTrim.get();
        if (now < scheduled && counters.size() <= maxCounters) {
            return;
        }
        if (nextTrim.compareAndSet(scheduled, now + 300_000)) {
            trim(now);
        }
    }

    private void trim(long now) {
        if (counters.size() <= maxCounters) {
            counters.entrySet().removeIf(entry -> {
                Counter counter = entry.getValue();
                synchronized (counter.lock) {
                    return expired(counter, now);
                }
            });
            return;
        }
        List<Map.Entry<String, Counter>> sorted = new ArrayList<>(counters.entrySet());
        sorted.sort(Comparator.comparingLong(entry -> entry.getValue().lastAccess));
        int target = Math.max(1, maxCounters / 2);
        for (Map.Entry<String, Counter> entry : sorted) {
            if (counters.size() <= target) {
                break;
            }
            counters.remove(entry.getKey(), entry.getValue());
        }
    }

    private String key(HttpMockRule rule) {
        Long environmentId = rule.getEnvironmentId();
        return (environmentId == null ? 0L : environmentId) + ":" + rule.getId();
    }

    /** One selected response plus the sequence evidence returned to the caller. */
    public record Selection(ResponseStep step, int stepNumber, int totalSteps,
                            long callNumber, String mode) {
    }

    private static final class Counter {
        private final Object lock = new Object();
        private ResponseSequence sequence;
        private long calls;
        private long lastAccess;

        private Counter(ResponseSequence sequence, long now) {
            this.sequence = sequence;
            this.lastAccess = now;
        }
    }
}
