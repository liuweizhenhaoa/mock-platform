package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Aggregates the invocation logs that already exist into "what actually answered in the last N hours",
 * per rule and per interface.
 *
 * <p>No new table and no new concept: a Case is an ordinary rule, so a Case's hit count is exactly the
 * count of matched HTTP logs carrying that rule id inside the window. Grouping happens in SQL so the
 * numbers stay true on a busy project, and only the newest row per group is read back — that is what
 * lets the workbench answer "谁在用这个 Case、上一次请求长什么样" without shipping request bodies.</p>
 *
 * <p>Three honest limits. The newest row of a group is picked by id, not by timestamp, because ids are
 * identity-generated and the log list already sorts by them; a miss carries only the concrete URL it
 * arrived on, because the platform never stored which rule <em>would</em> have answered, so misses are
 * listed per path and never invented per rule; and whether an asked-for Case was actually answered by the
 * Case it names is decided by {@link MockCaseMarker} — the same reading the runtime uses to echo the
 * marker — so the console can say "the fallback answered this" without guessing from a name.</p>
 *
 * <p>The totals have one more rule: a Case can be deleted while its log rows survive retention, and those
 * hits belong to no card the console can show. Counting them in {@code totals.hits} would make the bar
 * disagree with the cards underneath it, so the aggregation reads existing rules only and reports the
 * rest as {@code totals.orphanRules} / {@code totals.orphanHits}, which the console labels as such.</p>
 */
@Service
public class HttpRuleHitStatsService {

    /** The window the workbench advertises. Kept here so the console and the API say the same thing. */
    public static final int DEFAULT_WINDOW_HOURS = 24;
    public static final int MIN_WINDOW_HOURS = 1;
    public static final int MAX_WINDOW_HOURS = 24 * 30;

    /** Upper bound of distinct concrete paths listed; the miss total stays exact beyond it. */
    static final int PATH_GROUP_LIMIT = 200;
    /** Chunk size so a large rule list cannot build one enormous {@code in} clause. */
    private static final int CHUNK = 200;
    private static final int QUERY_TEXT_LIMIT = 200;
    /** Enough of the response summary for the console's fault-label regex to match on. */
    private static final int SUMMARY_TEXT_LIMIT = 240;
    private static final int CASE_TEXT_LIMIT = 80;
    private static final Pattern LEADING_STATUS = Pattern.compile("^(\\d{3})\\b");

    private final InvocationLogRepository logRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;

    public HttpRuleHitStatsService(InvocationLogRepository logRepository,
                                   HttpMockRuleRepository ruleRepository,
                                   JsonSupport jsonSupport) {
        this.logRepository = logRepository;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
    }

    /**
     * Hit statistics for one environment. Access to that environment is the caller's job (the
     * controller uses the same guard as the rule list), so a private environment of another user can
     * never be read through its traffic.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> stats(Long projectId, String environmentCode, Integer windowHours) {
        int hours = windowHours == null ? DEFAULT_WINDOW_HOURS : windowHours;
        Instant since = Instant.now().minus(hours, ChronoUnit.HOURS);
        List<RuleAggregate> counted = readRules(projectId, environmentCode, since);
        MissGroups misses = readPaths(projectId, environmentCode, since);
        List<PathAggregate> paths = misses.entries();
        Map<Long, HttpMockRule> knownRules = findRules(counted);
        Map<Long, Long> faultsByRule = readFaults(projectId, environmentCode, since);

        // A hit whose rule was deleted since belongs to no card, so it cannot be part of a total the
        // reader is supposed to reconcile with the cards below it. It stays visible as its own metric.
        List<RuleAggregate> rules = new ArrayList<>();
        List<RuleAggregate> orphans = new ArrayList<>();
        for (RuleAggregate rule : counted) {
            (knownRules.containsKey(rule.ruleId) ? rules : orphans).add(rule);
        }
        long orphanHits = orphans.stream().mapToLong(RuleAggregate::hits).sum();

        List<Long> evidenceIds = new ArrayList<>();
        rules.forEach(rule -> evidenceIds.add(rule.lastLogId));
        paths.forEach(path -> evidenceIds.add(path.lastLogId));
        Map<Long, Map<String, Object>> evidence = readEvidence(evidenceIds);

        long totalHits = rules.stream().mapToLong(RuleAggregate::hits).sum();
        // Fault counts follow the same orphan policy as hits: only counts owned by a visible card add
        // to the headline, so the bar reconciles with the cards underneath it.
        long totalFaults = rules.stream()
                .mapToLong(rule -> faultsByRule.getOrDefault(rule.ruleId, 0L))
                .sum();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", Instant.now().toString());
        result.put("since", since.toString());
        result.put("windowHours", hours);
        result.put("environment", environmentCode);
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("hits", totalHits);
        totals.put("misses", misses.total());
        totals.put("faults", totalFaults);
        totals.put("rulesWithHits", rules.size());
        totals.put("pathsWithMisses", paths.size());
        totals.put("orphanRules", orphans.size());
        totals.put("orphanHits", orphanHits);
        result.put("totals", totals);
        result.put("rules", ruleViews(rules, evidence, knownRules, faultsByRule));
        result.put("endpoints", endpointViews(rules, evidence, knownRules, faultsByRule));
        result.put("paths", pathViews(paths, evidence));
        result.put("pathGroupsTruncated", misses.truncated());
        return result;
    }

    /**
     * Fault-injected hit counts per rule inside the window. The pattern comes from the writer's own
     * prefix constant, so 「被故障注入拦截」 means exactly the rows whose summary starts with
     * {@code 000 mock 故障注入}.
     */
    private Map<Long, Long> readFaults(Long projectId, String environmentCode, Instant since) {
        Map<Long, Long> faults = new LinkedHashMap<>();
        for (Object[] row : logRepository.faultCountsByRule(projectId, "HTTP", environmentCode, since,
                HttpMockService.FAULT_SUMMARY_PREFIX + "%")) {
            if (row[0] instanceof Long ruleId) {
                faults.put(ruleId, number(row[1]));
            }
        }
        return faults;
    }

    private List<RuleAggregate> readRules(Long projectId, String environmentCode, Instant since) {
        List<RuleAggregate> rules = new ArrayList<>();
        for (Object[] row : logRepository.hitCountsByRule(projectId, "HTTP", environmentCode, since)) {
            if (row[0] == null || row[3] == null) {
                continue;
            }
            rules.add(new RuleAggregate((Long) row[0], number(row[1]), (Instant) row[2], (Long) row[3]));
        }
        // Newest activity first, keyed by row id rather than the timestamp: ids are unique and
        // identity-generated, so two requests in the same millisecond cannot swap places between
        // refreshes.
        rules.sort(Comparator.comparingLong(RuleAggregate::lastLogId).reversed());
        return rules;
    }

    /**
     * Folds (method, path, reason) rows into one entry per concrete URL, newest first. A row whose path
     * was never stored (logs older than the request columns) still counts in {@link MissGroups#total()}
     * but gets no entry: there is no URL to show and no card to attribute it to.
     */
    private MissGroups readPaths(Long projectId, String environmentCode, Instant since) {
        Map<String, PathAggregate> grouped = new LinkedHashMap<>();
        long total = 0;
        for (Object[] row : logRepository.missCountsByPath(projectId, "HTTP", environmentCode, since)) {
            String path = row[1] == null ? null : String.valueOf(row[1]).trim();
            String method = text(row[0]).toUpperCase(Locale.ROOT);
            String reason = row[2] == null || String.valueOf(row[2]).isBlank()
                    ? "UNKNOWN" : String.valueOf(row[2]);
            total += number(row[3]);
            if (path == null || path.isEmpty()) {
                continue;
            }
            PathAggregate entry = grouped.computeIfAbsent(method + " " + path,
                    ignored -> new PathAggregate(method, path));
            entry.misses += number(row[3]);
            entry.reasons.merge(reason, number(row[3]), Long::sum);
            Long lastId = (Long) row[5];
            if (lastId != null && (entry.lastLogId == null || lastId > entry.lastLogId)) {
                entry.lastMissAt = (Instant) row[4];
                entry.lastLogId = lastId;
            }
        }
        List<PathAggregate> all = grouped.values().stream()
                .filter(PathAggregate::hasEvidence)
                // Newest miss first, by row id: ids are unique, so the order cannot jitter between
                // refreshes the way a millisecond timestamp can.
                .sorted(Comparator.comparingLong(PathAggregate::logId).reversed())
                .toList();
        return new MissGroups(all.stream().limit(PATH_GROUP_LIMIT).toList(),
                total, all.size() > PATH_GROUP_LIMIT);
    }

    private List<Map<String, Object>> ruleViews(List<RuleAggregate> rules,
                                                Map<Long, Map<String, Object>> evidence,
                                                Map<Long, HttpMockRule> knownRules,
                                                Map<Long, Long> faultsByRule) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (RuleAggregate rule : rules) {
            HttpMockRule entity = knownRules.get(rule.ruleId);
            if (entity == null) {
                // stats() already routed deleted rules out of this list.
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("ruleId", rule.ruleId);
            // The card the row belongs to is the rule's own method+path, not the URL of one request
            // (a wildcard rule answers many URLs from one card).
            entry.put("endpointKey", endpointKey(entity));
            entry.put("ruleName", entity.getName());
            entry.put("hits", rule.hits);
            entry.put("faults", faultsByRule.getOrDefault(rule.ruleId, 0L));
            entry.put("lastHitAt", text(rule.lastHitAt));
            entry.putAll(evidenceView(rule.lastLogId, evidence, entity));
            views.add(entry);
        }
        return views;
    }

    /**
     * The interface roll-up a card needs: every rule that answered under {@code METHOD PATH}, their
     * combined count, and the newest single hit as the interface's evidence.
     */
    private List<Map<String, Object>> endpointViews(List<RuleAggregate> rules,
                                                    Map<Long, Map<String, Object>> evidence,
                                                    Map<Long, HttpMockRule> knownRules,
                                                    Map<Long, Long> faultsByRule) {
        Map<String, EndpointAggregate> grouped = new LinkedHashMap<>();
        for (RuleAggregate rule : rules) {
            HttpMockRule entity = knownRules.get(rule.ruleId);
            if (entity == null) {
                // Deleted rule: its hits are counted under totals.orphanHits instead, and guessing an
                // interface from one request path would put traffic on the wrong card.
                continue;
            }
            String key = endpointKey(entity);
            EndpointAggregate entry = grouped.computeIfAbsent(key,
                    ignored -> new EndpointAggregate(key, entity.getMethod(), entity.getPath()));
            entry.hits += rule.hits;
            entry.faults += faultsByRule.getOrDefault(rule.ruleId, 0L);
            if (entry.lastLogId == null || rule.lastLogId > entry.lastLogId) {
                entry.lastHitAt = rule.lastHitAt;
                entry.lastRuleId = rule.ruleId;
                entry.lastLogId = rule.lastLogId;
            }
        }
        List<Map<String, Object>> views = new ArrayList<>();
        for (EndpointAggregate entry : grouped.values()) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("key", entry.key);
            view.put("method", entry.method);
            view.put("path", entry.path);
            view.put("hits", entry.hits);
            view.put("faults", entry.faults);
            view.put("lastHitAt", text(entry.lastHitAt));
            view.put("lastRuleId", entry.lastRuleId);
            // The interface's newest hit is that rule's newest row, so one id serves both views.
            view.putAll(evidenceView(entry.lastLogId, evidence, knownRules.get(entry.lastRuleId)));
            views.add(view);
        }
        views.sort(Comparator.comparingLong((Map<String, Object> view) -> number(view.get("hits")))
                .reversed()
                .thenComparing(view -> String.valueOf(view.get("key"))));
        return views;
    }

    private List<Map<String, Object>> pathViews(List<PathAggregate> paths,
                                                Map<Long, Map<String, Object>> evidence) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (PathAggregate path : paths) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("method", path.method);
            entry.put("path", path.path);
            entry.put("misses", path.misses);
            entry.put("reasons", path.reasons);
            entry.put("lastMissAt", text(path.lastMissAt));
            // A miss has no answering rule, so it reports no Case owner and no claim verdict; the
            // request's own marker still shows as lastCaseHeader for the "nobody took this Case" hint.
            entry.putAll(evidenceView(path.lastLogId, evidence, null));
            views.add(entry);
        }
        return views;
    }

    /**
     * The newest row of a group, flattened onto its owner; absent when the row aged out of retention.
     *
     * <p>{@code answerer} is the rule that produced that row. Its own Case is reported beside the marker
     * the caller sent, and {@code lastCaseClaimed} says whether the two are the same Case — the one fact
     * the console needs to point out "a Case was asked for, the fallback answered" without reading rule
     * JSON in the browser. Null {@code answerer} (a miss) leaves both out.</p>
     */
    private Map<String, Object> evidenceView(Long logId, Map<Long, Map<String, Object>> evidence,
                                             HttpMockRule answerer) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lastLogId", logId);
        Map<String, Object> row = logId == null ? null : evidence.get(logId);
        String askedCase = row == null ? null : (String) row.get("caseHeader");
        out.put("lastTraceId", row == null ? null : row.get("traceId"));
        out.put("lastRuleName", row == null ? null : row.get("ruleName"));
        out.put("lastRequestMethod", row == null ? null : row.get("method"));
        out.put("lastRequestPath", row == null ? null : row.get("path"));
        out.put("lastRequestQuery", row == null ? null : row.get("query"));
        out.put("lastCaseHeader", askedCase);
        out.put("lastStatus", row == null ? null : row.get("status"));
        // The raw (truncated) summary travels so the console's own fault regex — the same one the log
        // page uses — can label 「超时/断连」 here without restating the marker text server-side.
        out.put("lastSummary", row == null ? null : row.get("summary"));
        out.put("lastDurationMs", row == null ? null : row.get("durationMs"));
        out.put("lastCaseName", answerer == null ? null : MockCaseMarker.caseNameOf(answerer, jsonSupport));
        // Claimed is the marker test the rule itself put on the request (legacy values match as
        // case-insensitive substrings), not a string comparison between the two names.
        out.put("lastCaseClaimed", MockCaseMarker.claimedBy(answerer, askedCase, jsonSupport));
        return out;
    }

    private Map<Long, Map<String, Object>> readEvidence(List<Long> ids) {
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();
        List<Long> distinct = ids.stream().filter(java.util.Objects::nonNull).distinct().toList();
        for (int from = 0; from < distinct.size(); from += CHUNK) {
            List<Long> chunk = distinct.subList(from, Math.min(from + CHUNK, distinct.size()));
            for (Object[] row : logRepository.evidenceByIds(chunk)) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("traceId", row[1]);
                entry.put("ruleName", row[3]);
                entry.put("method", row[4]);
                entry.put("path", row[5]);
                entry.put("query", row[6] == null ? null
                        : LogSanitizer.truncate(String.valueOf(row[6]), QUERY_TEXT_LIMIT));
                entry.put("caseHeader", caseHeaderOf(row[7] == null ? null : String.valueOf(row[7])));
                entry.put("status", leadingStatus(row[8] == null ? null : String.valueOf(row[8])));
                entry.put("summary", row[8] == null ? null
                        : LogSanitizer.truncate(String.valueOf(row[8]), SUMMARY_TEXT_LIMIT));
                entry.put("durationMs", row[9]);
                byId.put((Long) row[0], entry);
            }
        }
        return byId;
    }

    private Map<Long, HttpMockRule> findRules(List<RuleAggregate> rules) {
        List<Long> ids = rules.stream().map(RuleAggregate::ruleId).toList();
        Map<Long, HttpMockRule> byId = new LinkedHashMap<>();
        for (int from = 0; from < ids.size(); from += CHUNK) {
            List<Long> chunk = ids.subList(from, Math.min(from + CHUNK, ids.size()));
            ruleRepository.findAllById(chunk).forEach(rule -> byId.put(rule.getId(), rule));
        }
        return byId;
    }

    private static String endpointKey(HttpMockRule rule) {
        return text(rule.getMethod()).toUpperCase(Locale.ROOT) + " " + text(rule.getPath());
    }

    /** The mock response summary starts with the status ("200 {...}", "404 No mock rule matched"). */
    static Integer leadingStatus(String responseSummary) {
        if (responseSummary == null || responseSummary.isBlank()) {
            return null;
        }
        Matcher matcher = LEADING_STATUS.matcher(responseSummary.trim());
        if (!matcher.find()) {
            return null;
        }
        try {
            return Integer.valueOf(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The Case the caller asked for, read from the sanitized header block ("Name: value" lines). This
     * is the same text the log page's header filter searches, so the two views never disagree about
     * whether a request named a Case.
     */
    static String caseHeaderOf(String requestHeaders) {
        if (requestHeaders == null || requestHeaders.isBlank()) {
            return null;
        }
        for (String line : requestHeaders.split("\\r?\\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if (MockClientConfigService.CASE_HEADER.equalsIgnoreCase(line.substring(0, colon).trim())) {
                String value = line.substring(colon + 1).trim();
                return value.isEmpty() ? null : LogSanitizer.truncate(value, CASE_TEXT_LIMIT);
            }
        }
        return null;
    }

    private static long number(Object value) {
        return value instanceof Number cast ? cast.longValue() : 0L;
    }

    private static String text(Object value) {
        if (value == null) {
            return "";
        }
        return value instanceof Instant instant ? instant.toString() : String.valueOf(value);
    }

    /**
     * Missed requests inside the window: the listed path groups, the exact total (which also covers
     * rows with no stored path and groups beyond the listing cap), and whether the cap cut anything.
     */
    record MissGroups(List<PathAggregate> entries, long total, boolean truncated) {
    }

    private static final class RuleAggregate {
        private final Long ruleId;
        private final long hits;
        private final Instant lastHitAt;
        private final Long lastLogId;

        private RuleAggregate(Long ruleId, long hits, Instant lastHitAt, Long lastLogId) {
            this.ruleId = ruleId;
            this.hits = hits;
            this.lastHitAt = lastHitAt;
            this.lastLogId = lastLogId;
        }

        private long hits() {
            return hits;
        }

        private Long ruleId() {
            return ruleId;
        }

        private long lastLogId() {
            return lastLogId;
        }
    }

    private static final class PathAggregate {
        private final String method;
        private final String path;
        private final Map<String, Long> reasons = new LinkedHashMap<>();
        private long misses;
        private Instant lastMissAt;
        private Long lastLogId;

        private PathAggregate(String method, String path) {
            this.method = method;
            this.path = path;
        }

        /** Without a newest row there is nothing to link to, so the group is not listed. */
        private boolean hasEvidence() {
            return lastLogId != null;
        }

        private long logId() {
            return lastLogId;
        }
    }

    private static final class EndpointAggregate {
        private final String key;
        private final String method;
        private final String path;
        private long hits;
        private long faults;
        private Instant lastHitAt;
        private Long lastRuleId;
        private Long lastLogId;

        private EndpointAggregate(String key, String method, String path) {
            this.key = key;
            this.method = text(method).toUpperCase(Locale.ROOT);
            this.path = text(path);
        }
    }
}
