package com.example.mockplatform.service;

import com.example.mockplatform.repository.InvocationLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Turns the invocation logs of one environment into a zero-filled time series (hits / misses /
 * fault-injected answers per bucket) for the console's 「时间趋势」 panels.
 *
 * <p>No new table and no new columns: the buckets come straight from {@code created_at} via JPQL
 * {@code extract(...)}, which Hibernate translates per dialect, so the same statement runs on the
 * embedded H2 and on any external database the platform is deployed against.</p>
 *
 * <p>Two windows share one query shape. {@code hour} covers the advertised 近 24h (clamped to the
 * stats window bounds), {@code minute} covers the last 60 minutes for zooming into a burst. Either
 * way the series is floor-aligned (bucket {@code 14:00} counts 14:00:00–14:59.999 UTC) and the first
 * bucket of the window doubles as the {@code createdAt >=} filter, so the bucket sums always equal
 * {@code totals} — the chart and the numbers above it cannot disagree.</p>
 *
 * <p>Which rows count is decided by the same reads the workbench cards use: hits are matched HTTP
 * rows with a rule id inside the listed rule set, misses are the un-matched rows whose concrete
 * request path is in the listed path set, faults are the subset of those hits whose response summary
 * carries the platform's fault marker. Callers may drill (one rule, one URL); omitting the lists
 * makes the service derive the full candidate sets the cards already show, so the trend and the
 * cards fold the same traffic.</p>
 */
@Service
public class HitTrendService {

    /** Minute-granularity zoom window: one hour of per-minute bars. */
    public static final int MINUTE_BUCKETS = 60;
    /** Upper bound of ids/paths folded into one {@code in} clause. */
    public static final int MAX_FILTER_SIZE = 500;

    private final InvocationLogRepository logRepository;

    public HitTrendService(InvocationLogRepository logRepository) {
        this.logRepository = logRepository;
    }

    /**
     * @param minuteGranularity true → last {@link #MINUTE_BUCKETS} minutes per minute; false → per hour
     * @param windowHours       bucket count for the hour view (caller clamps to the stats bounds)
     * @param ruleIdFilter      drilled rule ids, or empty/null to fold every rule with hits in the window
     * @param pathFilter        drilled concrete request paths, or empty/null for every path with misses
     */
    @Transactional(readOnly = true)
    public Map<String, Object> trend(Long projectId, String environmentCode, boolean minuteGranularity,
                                     int windowHours, List<Long> ruleIdFilter, List<String> pathFilter) {
        Instant now = Instant.now();
        ChronoUnit step = minuteGranularity ? ChronoUnit.MINUTES : ChronoUnit.HOURS;
        int bucketCount = minuteGranularity ? MINUTE_BUCKETS : Math.max(1, windowHours);
        Instant to = now.truncatedTo(step);
        Instant from = to.minus((long) (bucketCount - 1), step);

        LinkedHashSet<Long> ruleIds = ruleIdFilter == null || ruleIdFilter.isEmpty()
                ? rulesWithHits(projectId, environmentCode, from)
                : new LinkedHashSet<>(ruleIdFilter);
        LinkedHashSet<String> paths = pathFilter == null || pathFilter.isEmpty()
                ? pathsWithMisses(projectId, environmentCode, from)
                : new LinkedHashSet<>(pathFilter);

        TreeMap<Instant, long[]> folded = new TreeMap<>();
        if (!ruleIds.isEmpty()) {
            List<Long> idList = capped(new ArrayList<>(ruleIds));
            accumulate(folded, logRepository.hitBucketsByMinute(projectId, "HTTP", environmentCode,
                    from, idList), 0);
            accumulate(folded, logRepository.faultBucketsByMinute(projectId, "HTTP", environmentCode,
                    from, idList, HttpMockService.FAULT_SUMMARY_PREFIX + "%"), 2);
        }
        if (!paths.isEmpty()) {
            List<String> pathList = paths.size() > MAX_FILTER_SIZE
                    ? new ArrayList<>(paths).subList(0, MAX_FILTER_SIZE) : new ArrayList<>(paths);
            accumulate(folded, logRepository.missBucketsByMinute(projectId, "HTTP", environmentCode,
                    from, pathList), 1);
        }
        if (!minuteGranularity) {
            folded = foldToHours(folded);
        }

        List<Map<String, Object>> buckets = new ArrayList<>(bucketCount);
        long totalHits = 0;
        long totalMisses = 0;
        long totalFaults = 0;
        Instant peakAt = null;
        long peakHits = -1;
        for (int i = 0; i < bucketCount; i++) {
            Instant t = from.plus((long) i, step);
            long[] counts = folded.getOrDefault(t, new long[3]);
            totalHits += counts[0];
            totalMisses += counts[1];
            totalFaults += counts[2];
            if (counts[0] > peakHits) {
                peakHits = counts[0];
                peakAt = t;
            }
            Map<String, Object> bucket = new LinkedHashMap<>();
            bucket.put("t", t.toString());
            bucket.put("hits", counts[0]);
            bucket.put("misses", counts[1]);
            bucket.put("faults", counts[2]);
            buckets.add(bucket);
        }

        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("hits", totalHits);
        totals.put("misses", totalMisses);
        totals.put("faults", totalFaults);
        totals.put("peak", peakHits > 0 ? Map.of("t", peakAt.toString(), "hits", peakHits) : null);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", now.toString());
        result.put("environment", environmentCode);
        result.put("granularity", minuteGranularity ? "minute" : "hour");
        result.put("bucketCount", bucketCount);
        result.put("bucketMinutes", minuteGranularity ? 1 : 60);
        result.put("from", from.toString());
        result.put("to", to.toString());
        result.put("rulesConsidered", ruleIds.size());
        result.put("pathsConsidered", paths.size());
        result.put("buckets", buckets);
        result.put("totals", totals);
        return result;
    }

    private LinkedHashSet<Long> rulesWithHits(Long projectId, String environmentCode, Instant since) {
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Object[] row : logRepository.hitCountsByRule(projectId, "HTTP", environmentCode, since)) {
            if (row[0] instanceof Long ruleId) {
                ids.add(ruleId);
            }
        }
        return ids;
    }

    private LinkedHashSet<String> pathsWithMisses(Long projectId, String environmentCode, Instant since) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (Object[] row : logRepository.missCountsByPath(projectId, "HTTP", environmentCode, since)) {
            if (row[1] != null && !String.valueOf(row[1]).isBlank()) {
                paths.add(String.valueOf(row[1]).trim());
            }
        }
        return paths;
    }

    /**
     * Rows arrive as (year, month, day, hour, minute, [extra], count) from the extract-based group-bys
     * (miss rows carry no id column); each row adds {@code count} into slot {@code index} of its
     * floor-aligned minute bucket.
     */
    private void accumulate(TreeMap<Instant, long[]> folded, List<Object[]> rows, int index) {
        for (Object[] row : rows) {
            Instant bucket = bucketInstant(row[0], row[1], row[2], row[3], row[4]);
            long count = row[row.length - 1] instanceof Number number ? number.longValue() : 0L;
            if (count <= 0) {
                continue;
            }
            folded.computeIfAbsent(bucket, ignored -> new long[3])[index] += count;
        }
    }

    private TreeMap<Instant, long[]> foldToHours(TreeMap<Instant, long[]> perMinute) {
        TreeMap<Instant, long[]> perHour = new TreeMap<>();
        perMinute.forEach((minute, counts) -> {
            long[] target = perHour.computeIfAbsent(minute.truncatedTo(ChronoUnit.HOURS),
                    ignored -> new long[3]);
            for (int i = 0; i < counts.length; i++) {
                target[i] += counts[i];
            }
        });
        return perHour;
    }

    private static Instant bucketInstant(Object year, Object month, Object day, Object hour, Object minute) {
        return LocalDateTime.of(asInt(year, 1970), asInt(month, 1), asInt(day, 1),
                asInt(hour, 0), asInt(minute, 0)).toInstant(ZoneOffset.UTC);
    }

    private static int asInt(Object value, int fallback) {
        return value instanceof Number number ? number.intValue() : fallback;
    }

    private static List<Long> capped(List<Long> ids) {
        return ids.size() > MAX_FILTER_SIZE ? ids.subList(0, MAX_FILTER_SIZE) : ids;
    }
}
