package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The aggregation contract, without a database: what counts as a hit, which window is asked for, how a
 * miss is folded per URL, whether an asked-for Case was actually claimed, and what happens when the
 * evidence row is gone. The numbers shown in the console are only trustworthy if these stay true, so they
 * are asserted here instead of in a browser.
 */
class HttpRuleHitStatsServiceTest {

    private final InvocationLogRepository logRepository = mock(InvocationLogRepository.class);
    private final HttpMockRuleRepository ruleRepository = mock(HttpMockRuleRepository.class);
    private final HttpRuleHitStatsService service =
            new HttpRuleHitStatsService(logRepository, ruleRepository, new JsonSupport(new ObjectMapper()));

    @Test
    void countsOnlyMatchedHttpRowsInsideTheWindowForThatEnvironment() {
        Instant now = Instant.now();
        when(logRepository.hitCountsByRule(eq(7L), eq("HTTP"), eq("dev"), any()))
                .thenReturn(List.of(
                        new Object[]{21L, 3L, now.minus(2, ChronoUnit.MINUTES), 900L},
                        new Object[]{22L, 1L, now.minus(5, ChronoUnit.HOURS), 800L}));
        when(logRepository.missCountsByPath(eq(7L), eq("HTTP"), eq("dev"), any())).thenReturn(List.of());
        when(ruleRepository.findAllById(any())).thenReturn(List.of(
                rule(21L, "POST", "/api/pay", "{\"X-Mock-Case\":\"declined\"}"),
                rule(22L, "POST", "/api/pay", null)));
        when(logRepository.evidenceByIds(any())).thenReturn(List.of(
                evidence(900L, "tr-b", 21L, "pay-declined", "POST", "/api/pay", "tenant=acme",
                        "x-mock-case: declined\ncontent-type: application/json", "200 {\"ok\":true}", 14L),
                evidence(800L, "tr-a", 22L, "pay-default", "POST", "/api/pay", null,
                        "content-type: application/json", "200 {\"ok\":true}", 3L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        ArgumentCaptor<Instant> since = ArgumentCaptor.forClass(Instant.class);
        verify(logRepository).hitCountsByRule(eq(7L), eq("HTTP"), eq("dev"), since.capture());
        verify(logRepository).missCountsByPath(eq(7L), eq("HTTP"), eq("dev"), any());
        // The advertised default really is the last 24 hours, not "everything the log page can see".
        assertThat(Duration.between(since.getValue(), now.minus(24, ChronoUnit.HOURS))).isLessThan(Duration.ofSeconds(30));

        assertThat(stats).containsEntry("windowHours", 24).containsEntry("environment", "dev");
        assertThat(asMap(stats.get("totals")))
                .containsEntry("hits", 4L)
                .containsEntry("misses", 0L)
                .containsEntry("rulesWithHits", 2)
                // Nothing was deleted here, so the separate line stays at zero rather than disappearing.
                .containsEntry("orphanRules", 0)
                .containsEntry("orphanHits", 0L);

        List<Map<String, Object>> rules = rows(stats.get("rules"));
        assertThat(rules).hasSize(2);
        // Newest first, so a busy interface reads the same way on every refresh.
        assertThat(rules.get(0)).containsEntry("ruleId", 21L)
                .containsEntry("endpointKey", "POST /api/pay")
                .containsEntry("hits", 3L)
                .containsEntry("lastLogId", 900L)
                .containsEntry("lastTraceId", "tr-b")
                .containsEntry("lastRuleName", "pay-declined")
                .containsEntry("lastRequestQuery", "tenant=acme")
                .containsEntry("lastCaseHeader", "declined")
                .containsEntry("lastCaseName", "declined")
                .containsEntry("lastCaseClaimed", true)
                .containsEntry("lastStatus", 200)
                .containsEntry("lastDurationMs", 14L);
        // The fallback owns no Case and this request asked for none, so there is nothing to claim.
        assertThat(rules.get(1)).containsEntry("ruleId", 22L)
                .containsEntry("lastCaseHeader", null)
                .containsEntry("lastCaseName", null)
                .containsEntry("lastCaseClaimed", null);

        List<Map<String, Object>> endpoints = rows(stats.get("endpoints"));
        assertThat(endpoints).hasSize(1);
        assertThat(endpoints.get(0)).containsEntry("key", "POST /api/pay")
                .containsEntry("hits", 4L)
                .containsEntry("lastRuleId", 21L)
                .containsEntry("lastTraceId", "tr-b")
                // The interface's evidence is its newest rule's evidence, verdict included.
                .containsEntry("lastCaseName", "declined")
                .containsEntry("lastCaseClaimed", true);
    }

    @Test
    void honoursAnExplicitWindowAndKeepsCountsWhenEvidenceAgedOut() {
        Instant now = Instant.now();
        when(logRepository.hitCountsByRule(eq(7L), eq("HTTP"), eq("dev"), any()))
                .thenReturn(List.<Object[]>of(new Object[]{31L, 9L, now.minus(30, ChronoUnit.MINUTES), 777L}));
        when(logRepository.missCountsByPath(eq(7L), eq("HTTP"), eq("dev"), any())).thenReturn(List.of());
        when(ruleRepository.findAllById(any())).thenReturn(List.of(rule(31L, "GET", "/api/users")));
        // Retention already pruned that row: the count is still true, so the UI must not lose it.
        when(logRepository.evidenceByIds(any())).thenReturn(List.of());

        Map<String, Object> stats = service.stats(7L, "dev", 48);

        assertThat(stats).containsEntry("windowHours", 48);
        assertThat(rows(stats.get("rules")).get(0))
                .containsEntry("hits", 9L)
                .containsEntry("lastLogId", 777L)
                .containsEntry("lastTraceId", null)
                .containsEntry("lastStatus", null)
                .containsEntry("lastCaseHeader", null)
                .containsEntry("lastCaseClaimed", null)
                .containsEntry("lastRequestPath", null);
    }

    @Test
    void missesFoldPerConcreteUrlWithTheirReasonsAndStaySeparateFromRules() {
        Instant now = Instant.now();
        when(logRepository.hitCountsByRule(any(), any(), any(), any())).thenReturn(List.of());
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of(
                new Object[]{"post", "/api/pay", "NO_RULE", 2L, now.minus(1, ChronoUnit.MINUTES), 502L},
                new Object[]{"POST", "/api/pay", "MISSING_ENV", 1L, now.minus(9, ChronoUnit.MINUTES), 501L},
                new Object[]{"GET", "/api/gone", null, 1L, now.minus(3, ChronoUnit.MINUTES), 500L},
                // A legacy row without the request columns counts, but has no URL to attribute.
                new Object[]{null, null, "NO_RULE", 4L, now.minus(4, ChronoUnit.MINUTES), 400L}));
        when(logRepository.evidenceByIds(any())).thenReturn(List.of(
                evidence(502L, "tr-m1", null, null, "POST", "/api/pay", null,
                        "x-mock-case: typo", "404 No mock rule matched", 2L),
                evidence(501L, "tr-m0", null, null, "POST", "/api/pay", null, null, "400 X-Mock-Env required", 1L),
                evidence(500L, "tr-m2", null, null, "GET", "/api/gone", null, null, "404 No mock rule matched", 1L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        assertThat(asMap(stats.get("totals")))
                .containsEntry("hits", 0L)
                // 2 + 1 + 1 + 4: the total covers the unattributable rows the list cannot show.
                .containsEntry("misses", 8L)
                .containsEntry("rulesWithHits", 0)
                .containsEntry("pathsWithMisses", 2);

        List<Map<String, Object>> paths = rows(stats.get("paths"));
        assertThat(paths).extracting(entry -> entry.get("method") + " " + entry.get("path"))
                .containsExactly("POST /api/pay", "GET /api/gone");
        assertThat(paths.get(0)).containsEntry("misses", 3L).containsEntry("lastLogId", 502L)
                .containsEntry("lastStatus", 404).containsEntry("lastCaseHeader", "typo")
                // Nobody answered, so there is no answering rule and the aggregation refuses to guess a
                // verdict: the console says "no rule matched" instead of "the fallback took it".
                .containsEntry("lastCaseName", null).containsEntry("lastCaseClaimed", null);
        assertThat(asMap(paths.get(0).get("reasons")))
                .containsEntry("NO_RULE", 2L).containsEntry("MISSING_ENV", 1L);
        assertThat(asMap(paths.get(1).get("reasons"))).containsEntry("UNKNOWN", 1L);
        assertThat(stats.get("pathGroupsTruncated")).isEqualTo(false);
    }

    @Test
    void keepsDeletedRuleHitsOutOfTheTotalsAndReportsThemAsTheirOwnLine() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any())).thenReturn(List.of(
                new Object[]{41L, 2L, Instant.now(), 600L},
                new Object[]{42L, 5L, Instant.now(), 601L}));
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());
        // 41 was deleted; 42 is still a Case the workbench shows a card for.
        when(ruleRepository.findAllById(any())).thenReturn(List.of(rule(42L, "POST", "/api/pay")));
        when(logRepository.evidenceByIds(any())).thenReturn(List.of(
                evidence(600L, "tr-x", 41L, "gone-rule", "POST", "/api/old", null, null, "200 {}", 5L),
                evidence(601L, "tr-y", 42L, "pay-live", "POST", "/api/pay", null, null, "200 {}", 6L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        // The bar now adds up to the cards: 5, not 7. The two hits of the deleted rule are still disclosed,
        // just on their own labelled line.
        assertThat(asMap(stats.get("totals")))
                .containsEntry("hits", 5L)
                .containsEntry("rulesWithHits", 1)
                .containsEntry("orphanRules", 1)
                .containsEntry("orphanHits", 2L);
        assertThat(rows(stats.get("rules"))).extracting(entry -> entry.get("ruleId"))
                .containsExactly(42L);
        assertThat(rows(stats.get("endpoints"))).extracting(entry -> entry.get("hits"))
                .containsExactly(5L);
    }

    @Test
    void marksARequestTheFallbackAnsweredAsAnUnclaimedCase() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any()))
                .thenReturn(List.<Object[]>of(new Object[]{51L, 1L, Instant.now(), 700L}));
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());
        // The interface's default answer: an ordinary rule, not keyed on the marker header.
        when(ruleRepository.findAllById(any())).thenReturn(List.of(rule(51L, "POST", "/api/pay", null)));
        when(logRepository.evidenceByIds(any())).thenReturn(List.<Object[]>of(
                evidence(700L, "tr-typo", 51L, "pay-default", "POST", "/api/pay", null,
                        "x-mock-case: nope-xyz", "200 {}", 27L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        assertThat(rows(stats.get("rules")).get(0))
                .containsEntry("lastCaseHeader", "nope-xyz")
                .containsEntry("lastCaseName", null)
                .containsEntry("lastCaseClaimed", false);
    }

    @Test
    void anAskedCaseAndTheCaseThatAnsweredDisagreeEvenWhenBothAreRealCases() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any()))
                .thenReturn(List.<Object[]>of(new Object[]{61L, 1L, Instant.now(), 800L}));
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());
        // A Case rule reached without its own marker (a higher priority business rule, or a stale switch).
        when(ruleRepository.findAllById(any()))
                .thenReturn(List.of(rule(61L, "POST", "/api/pay", "{\"X-Mock-Case\":\"risk-hold\"}")));
        when(logRepository.evidenceByIds(any())).thenReturn(List.<Object[]>of(
                evidence(800L, "tr-mix", 61L, "pay-risk", "POST", "/api/pay", null,
                        "X-Mock-Case: declined", "200 {}", 4L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        assertThat(rows(stats.get("rules")).get(0))
                .containsEntry("lastCaseHeader", "declined")
                .containsEntry("lastCaseName", "risk-hold")
                .containsEntry("lastCaseClaimed", false);
    }

    @Test
    void aCaseRuleAnsweringWithoutAMarkerIsNotAClaimedByAnyone() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any()))
                .thenReturn(List.<Object[]>of(new Object[]{71L, 1L, Instant.now(), 900L}));
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());
        when(ruleRepository.findAllById(any()))
                .thenReturn(List.of(rule(71L, "POST", "/api/pay", "{\"X-Mock-Case\":\"declined\"}")));
        when(logRepository.evidenceByIds(any())).thenReturn(List.<Object[]>of(
                evidence(900L, "tr-plain", 71L, "pay-declined", "POST", "/api/pay", null,
                        "content-type: application/json", "200 {}", 4L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        Map<String, Object> row = rows(stats.get("rules")).get(0);
        assertThat(row).containsEntry("lastCaseName", "declined").containsEntry("lastCaseClaimed", null);
        // The verdict is only about a request that asked for something; nobody asked here.
        assertThat(row.get("lastCaseHeader")).isNull();
    }

    @Test
    void aWildcardMarkerConditionAdvertisesNoCaseName() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any()))
                .thenReturn(List.<Object[]>of(new Object[]{81L, 1L, Instant.now(), 950L}));
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());
        // "Any request that carries the header" is not a switchable Case, so it must not read as claimed.
        when(ruleRepository.findAllById(any()))
                .thenReturn(List.of(rule(81L, "POST", "/api/pay", "{\"X-Mock-Case\":\"*\"}")));
        when(logRepository.evidenceByIds(any())).thenReturn(List.<Object[]>of(
                evidence(950L, "tr-any", 81L, "pay-any", "POST", "/api/pay", null,
                        "x-mock-case: whatever", "200 {}", 4L)));

        Map<String, Object> stats = service.stats(7L, "dev", null);

        assertThat(rows(stats.get("rules")).get(0))
                .containsEntry("lastCaseHeader", "whatever")
                .containsEntry("lastCaseName", null)
                .containsEntry("lastCaseClaimed", false);
    }

    @Test
    void anEnvironmentWithoutTrafficReportsAnEmptyWindowInsteadOfGuessing() {
        when(logRepository.hitCountsByRule(any(), any(), any(), any())).thenReturn(List.of());
        when(logRepository.missCountsByPath(any(), any(), any(), any())).thenReturn(List.of());

        Map<String, Object> stats = service.stats(7L, "dev", null);

        assertThat(asMap(stats.get("totals")))
                .containsEntry("hits", 0L)
                .containsEntry("misses", 0L)
                .containsEntry("rulesWithHits", 0)
                .containsEntry("pathsWithMisses", 0)
                .containsEntry("orphanRules", 0)
                .containsEntry("orphanHits", 0L);
        assertThat(stats.get("rules")).isEqualTo(List.of());
        assertThat(stats.get("endpoints")).isEqualTo(List.of());
        assertThat(stats.get("paths")).isEqualTo(List.of());
        assertThat(String.valueOf(stats.get("since"))).isNotBlank();
    }

    @Test
    void readsTheStatusAndTheAskedCaseFromTheColumnsTheMockAlreadyWrites() {
        assertThat(HttpRuleHitStatsService.leadingStatus("200 {\"ok\":true}")).isEqualTo(200);
        assertThat(HttpRuleHitStatsService.leadingStatus("404 No mock rule matched")).isEqualTo(404);
        assertThat(HttpRuleHitStatsService.leadingStatus("500 mock delay interrupted")).isEqualTo(500);
        assertThat(HttpRuleHitStatsService.leadingStatus("{ \"no\": \"status\" }")).isNull();
        assertThat(HttpRuleHitStatsService.leadingStatus(null)).isNull();
        assertThat(HttpRuleHitStatsService.leadingStatus("99 {}")).isNull();

        assertThat(HttpRuleHitStatsService.caseHeaderOf("x-mock-case: declined\nhost: 127.0.0.1"))
                .isEqualTo("declined");
        // Header names keep the caller's casing; the value may be padded.
        assertThat(HttpRuleHitStatsService.caseHeaderOf("X-Mock-Case:   risk-hold")).isEqualTo("risk-hold");
        assertThat(HttpRuleHitStatsService.caseHeaderOf("content-type: application/json")).isNull();
        assertThat(HttpRuleHitStatsService.caseHeaderOf("x-mock-case:")).isNull();
        assertThat(HttpRuleHitStatsService.caseHeaderOf(null)).isNull();
    }

    private static HttpMockRule rule(Long id, String method, String path) {
        return rule(id, method, path, null);
    }

    /** A stored rule, optionally keyed on the marker header the way a hand-switchable Case is. */
    private static HttpMockRule rule(Long id, String method, String path, String matchHeaders) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setName(method + " " + path);
        rule.setMethod(method);
        rule.setPath(path);
        rule.setMatchHeaders(matchHeaders);
        return rule;
    }

    private static Object[] evidence(Long id, String traceId, Long ruleId, String ruleName, String method,
                                     String path, String query, String headers, String responseSummary,
                                     long durationMs) {
        return new Object[]{id, traceId, ruleId, ruleName, method, path, query, headers,
                responseSummary, durationMs, Instant.now(), null};
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
