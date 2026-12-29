package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.service.HitTrendService.Granularity;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Round-5 hit trend: the 近 24h aggregation gains a zero-filled time series (hour / minute
 * granularity, computed from existing log columns — no new table), drill filters for the URL and
 * rule entries, and honest abnormal-hit accounting (misses plus fault-injected answers) shared by
 * the cards, the trend endpoint and the log page's 「故障注入」 filter. Bucket sums must equal the
 * reported totals, and the fault counts must follow the same orphan policy the hit numbers use.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:hit-trend;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HitTrendIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FAULT_SUMMARY =
            "000 mock 故障注入「连接断开」：响应头已发出，响应体（21 字节）未返回，连接由服务端关闭";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HitTrendService hitTrendService;
    @Autowired
    private InvocationLogRepository logRepository;

    @Test
    @SuppressWarnings("unchecked")
    void theHourSeriesIsZeroFilledAndItsBucketsAddUpToTheTotals() {
        Project project = project("TRENDHOUR");
        Instant anchor = Instant.now().truncatedTo(ChronoUnit.HOURS);

        // 规则 A：h-2 两次、h-1 一次（其中故障注入）、h-6 一次；规则 B：h-2 一次。
        seedHit(project, "GET /a", "A hit", anchor.minus(2, ChronoUnit.HOURS), null);
        seedHit(project, "GET /a", "A hit", anchor.minus(2, ChronoUnit.HOURS).plusSeconds(30), null);
        seedHit(project, "GET /a", FAULT_SUMMARY, anchor.minus(1, ChronoUnit.HOURS), FAULT_SUMMARY);
        seedHit(project, "GET /a", "A hit", anchor.minus(6, ChronoUnit.HOURS), null);
        seedHit(project, "GET /b", "B hit", anchor.minus(2, ChronoUnit.HOURS), null);
        // 未命中：/api/gone 在 h-3 两次、/api/other 在 h-4 一次。
        seedMiss(project, "/api/gone", anchor.minus(3, ChronoUnit.HOURS));
        seedMiss(project, "/api/gone", anchor.minus(3, ChronoUnit.HOURS).plusSeconds(20));
        seedMiss(project, "/api/other", anchor.minus(4, ChronoUnit.HOURS));
        // 干扰行：另一个环境的同路径命中，绝不许串进本环境的曲线。
        seedHit(project, "GET /a", "other env", anchor.minus(1, ChronoUnit.HOURS), null, "prod", null);

        Map<String, Object> trend = hitTrendService.trend(project.getId(), "default", Granularity.HOUR, 24,
                null, null);
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) trend.get("buckets");
        assertThat(buckets).hasSize(24);
        assertThat(trend).containsEntry("granularity", "hour").containsEntry("bucketMinutes", 60);

        Map<String, Object> totals = asMap(trend.get("totals"));
        assertThat(totals).containsEntry("hits", 5L).containsEntry("misses", 3L)
                .containsEntry("faults", 1L);

        // 每个桶求和必须等于 totals：图上的柱子和图中的数字不许打架。
        assertThat(buckets.stream().mapToLong(b -> (Long) b.get("hits")).sum()).isEqualTo(5L);
        assertThat(buckets.stream().mapToLong(b -> (Long) b.get("misses")).sum()).isEqualTo(3L);
        assertThat(buckets.stream().mapToLong(b -> (Long) b.get("faults")).sum()).isEqualTo(1L);

        Map<String, Object> twoHoursAgo = bucketAt(buckets, anchor.minus(2, ChronoUnit.HOURS));
        assertThat(twoHoursAgo).containsEntry("hits", 3L).containsEntry("misses", 0L);
        Map<String, Object> oneHourAgo = bucketAt(buckets, anchor.minus(1, ChronoUnit.HOURS));
        assertThat(oneHourAgo).containsEntry("hits", 1L).containsEntry("faults", 1L);
        Map<String, Object> threeHoursAgo = bucketAt(buckets, anchor.minus(3, ChronoUnit.HOURS));
        assertThat(threeHoursAgo).containsEntry("misses", 2L).containsEntry("hits", 0L);
        // 空窗也给出桶：零填充由桶数量证明（24 个桶里只有活动分钟有数）。
        assertThat(bucketAt(buckets, anchor.minus(12, ChronoUnit.HOURS)))
                .containsEntry("hits", 0L).containsEntry("misses", 0L).containsEntry("faults", 0L);

        Map<String, Object> peak = asMap(totals.get("peak"));
        assertThat(peak.get("t")).isEqualTo(anchor.minus(2, ChronoUnit.HOURS).toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theMinuteViewZoomsIntoTheLastHourAndIgnoresOlderRows() {
        Project project = project("TRENDMIN");
        Instant now = Instant.now();
        seedHit(project, "GET /a", "recent", now.minus(1, ChronoUnit.MINUTES), null);
        seedHit(project, "GET /a", "recent", now.minus(2, ChronoUnit.MINUTES), null);
        seedMiss(project, "/api/gone", now.minus(3, ChronoUnit.MINUTES));
        // 90 分钟前：在 60 分钟窗之外，任何粒度都不该出现。
        seedHit(project, "GET /a", "stale", now.minus(90, ChronoUnit.MINUTES), null);

        Map<String, Object> trend = hitTrendService.trend(project.getId(), "default", Granularity.MINUTE, 24,
                null, null);
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) trend.get("buckets");
        assertThat(buckets).hasSize(60);
        assertThat(trend).containsEntry("granularity", "minute").containsEntry("bucketMinutes", 1);
        assertThat(asMap(trend.get("totals")))
                .containsEntry("hits", 2L).containsEntry("misses", 1L).containsEntry("faults", 0L);
        // 末桶必须就是接口自己声明的窗口右端点（当前整分钟），而不是种子时刻的猜测。
        Instant to = Instant.parse(String.valueOf(trend.get("to")));
        assertThat(to).isBetween(now.truncatedTo(ChronoUnit.MINUTES),
                now.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES));
        assertThat(buckets.get(59).get("t")).isEqualTo(to.toString());
    }

    @Test
    void drillingByRulesAndPathsNarrowsTheSeriesToTheDrilledTraffic() {
        Project project = project("TRENNDRILL");
        Instant anchor = Instant.now().truncatedTo(ChronoUnit.HOURS);
        long ruleA = seedHit(project, "GET /a", "A hit", anchor.minus(1, ChronoUnit.HOURS), null)
                .getRuleId();
        seedHit(project, "GET /a", FAULT_SUMMARY, anchor.minus(1, ChronoUnit.HOURS), FAULT_SUMMARY);
        seedHit(project, "GET /b", "B hit", anchor.minus(1, ChronoUnit.HOURS), null);
        seedMiss(project, "/api/gone", anchor.minus(1, ChronoUnit.HOURS));
        seedMiss(project, "/api/gone", anchor.minus(1, ChronoUnit.HOURS).plusSeconds(5));
        seedMiss(project, "/api/other", anchor.minus(1, ChronoUnit.HOURS));

        Map<String, Object> drilled = hitTrendService.trend(project.getId(), "default", Granularity.HOUR, 24,
                List.of(ruleA), List.of("/api/gone"));
        Map<String, Object> totals = asMap(drilled.get("totals"));
        assertThat(totals).containsEntry("hits", 2L).containsEntry("misses", 2L)
                .containsEntry("faults", 1L);
        assertThat(drilled).containsEntry("rulesConsidered", 1).containsEntry("pathsConsidered", 1);
    }

    @Test
    void hitStatsCarryFaultCountsAndTheRawSummaryForTheChineseBadge() throws Exception {
        Project project = project("TRENDFOLD");
        HttpMockRule rule = httpRuleService.create(project.getId(), rule("trend-rule", "/api/live"));
        Instant anchor = Instant.now().truncatedTo(ChronoUnit.HOURS);
        seedHit(project, "GET /api/live", "200 ok", anchor.minus(1, ChronoUnit.HOURS), null,
                "default", rule.getId());
        seedHit(project, "GET /api/live", FAULT_SUMMARY, anchor.minus(1, ChronoUnit.HOURS)
                .plusSeconds(10), FAULT_SUMMARY, "default", rule.getId());
        seedMiss(project, "/api/gone", anchor.minus(1, ChronoUnit.HOURS));

        String body = mockMvc.perform(get("/api/projects/" + project.getId()
                        + "/http-rules/hit-stats")
                        .param("environment", "default")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        Map<String, Object> stats = JSON.readValue(body, Map.class);

        // 数字来自 JSON，Integer/Long 装箱不固定，统一按 Number 比较。
        Map<String, Object> statsTotals = asMap(stats.get("totals"));
        assertThat(num(statsTotals, "hits")).isEqualTo(2L);
        assertThat(num(statsTotals, "faults")).isEqualTo(1L);
        assertThat(num(statsTotals, "misses")).isEqualTo(1L);
        List<Map<String, Object>> rules = (List<Map<String, Object>>) stats.get("rules");
        assertThat(rules).hasSize(1);
        assertThat(num(rules.get(0), "faults")).isEqualTo(1L);
        assertThat((String) rules.get(0).get("lastSummary"))
                .startsWith(HttpMockService.FAULT_SUMMARY_PREFIX);
        List<Map<String, Object>> endpoints = (List<Map<String, Object>>) stats.get("endpoints");
        assertThat(endpoints).hasSize(1);
        assertThat(num(endpoints.get(0), "faults")).isEqualTo(1L);
    }

    @Test
    void theFaultFilterKeepsOnlyInjectedRowsInListAndExport() throws Exception {
        Project project = project("TRENDFILT");
        Instant anchor = Instant.now().truncatedTo(ChronoUnit.HOURS);
        seedHit(project, "GET /ok", "200 ok", anchor, null);
        seedHit(project, "GET /bad", FAULT_SUMMARY, anchor, FAULT_SUMMARY);
        seedMiss(project, "/api/gone", anchor);

        String path = "/api/projects/" + project.getId() + "/logs";
        mockMvc.perform(get(path).param("fault", "true").header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].responseSummary")
                        .value(containsString(HttpMockService.FAULT_SUMMARY_PREFIX)));
        mockMvc.perform(get(path).param("fault", "true").param("matched", "false")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(get(path).header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(3));

        mockMvc.perform(get(path + "/export").param("fault", "true").header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Export-Count", "1"));
    }

    @Test
    void theTrendEndpointGuardsItsParametersLikeTheStatsEndpoint() throws Exception {
        Project project = project("TRENDSAFE");

        mockMvc.perform(get("/api/projects/" + project.getId() + "/http-rules/hit-trend")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("environment is required")));
        mockMvc.perform(get("/api/projects/" + project.getId() + "/http-rules/hit-trend")
                        .param("environment", "default").param("granularity", "week")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("hour, minute or day")));
        mockMvc.perform(get("/api/projects/" + project.getId() + "/http-rules/hit-trend")
                        .param("environment", "default").param("hours", "0")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("hours must be between")));
        var oversize = IntStream.rangeClosed(1, HitTrendService.MAX_FILTER_SIZE + 1)
                .mapToObj(i -> "ruleIds=" + i)
                .reduce((a, b) -> a + "&" + b).orElse("");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/projects/" + project.getId() + "/http-rules/hit-trend?" + oversize)
                        .param("environment", "default")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("ruleIds 最多")));

        mockMvc.perform(get("/api/projects/" + project.getId() + "/http-rules/hit-trend")
                        .param("environment", "default").param("granularity", "minute")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bucketCount").value(60));

        mockMvc.perform(get("/api/projects/" + project.getId() + "/http-rules/hit-trend")
                        .param("environment", "default").param("granularity", "day")
                        .param("hours", "168").header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.granularity").value("day"))
                .andExpect(jsonPath("$.bucketCount").value(7))
                .andExpect(jsonPath("$.bucketMinutes").value(1440));
    }

    /**
     * 近 7 天 / 近 30 天长窗：同一批分钟行折叠成 UTC 自然日，桶和仍恒等于 totals，
     * 窗口外的行（8 天前）在 7 天档不可见、在 30 天档出现。
     */
    @Test
    @SuppressWarnings("unchecked")
    void theDayViewFoldsCalendarDaysAndScalesWithTheWindow() {
        Project project = project("TRENDDAY");
        Instant today = Instant.now().truncatedTo(ChronoUnit.DAYS);

        seedHit(project, "GET /a", "today one", today.plusSeconds(60), null);
        seedHit(project, "GET /a", "today two", today.plusSeconds(120), null);
        seedHit(project, "GET /a", FAULT_SUMMARY, today.minus(1, ChronoUnit.DAYS)
                .plusSeconds(3600), FAULT_SUMMARY);
        seedMiss(project, "/api/gone", today.minus(2, ChronoUnit.DAYS).plusSeconds(1800));
        // 8 天前：7 天档之外、30 天档之内。
        seedHit(project, "GET /a", "long ago", today.minus(8, ChronoUnit.DAYS)
                .plusSeconds(7200), null);

        Map<String, Object> week = hitTrendService.trend(project.getId(), "default", Granularity.DAY,
                168, null, null);
        List<Map<String, Object>> weekBuckets = (List<Map<String, Object>>) week.get("buckets");
        assertThat(weekBuckets).hasSize(7);
        assertThat(week).containsEntry("granularity", "day").containsEntry("bucketMinutes", 1440);
        assertThat(Instant.parse(String.valueOf(week.get("from"))))
                .isEqualTo(today.minus(6, ChronoUnit.DAYS));
        assertThat(Instant.parse(String.valueOf(week.get("to")))).isEqualTo(today);

        Map<String, Object> weekTotals = asMap(week.get("totals"));
        assertThat(weekTotals).containsEntry("hits", 3L).containsEntry("misses", 1L)
                .containsEntry("faults", 1L);
        assertThat(weekBuckets.stream().mapToLong(b -> (Long) b.get("hits")).sum()).isEqualTo(3L);
        assertThat(weekBuckets.stream().mapToLong(b -> (Long) b.get("misses")).sum()).isEqualTo(1L);
        assertThat(weekBuckets.stream().mapToLong(b -> (Long) b.get("faults")).sum()).isEqualTo(1L);

        assertThat(bucketAt(weekBuckets, today)).containsEntry("hits", 2L);
        assertThat(bucketAt(weekBuckets, today.minus(1, ChronoUnit.DAYS)))
                .containsEntry("hits", 1L).containsEntry("faults", 1L);
        assertThat(bucketAt(weekBuckets, today.minus(2, ChronoUnit.DAYS)))
                .containsEntry("misses", 1L).containsEntry("hits", 0L);
        // 空白天也补零桶，7 根柱子一根不少。
        assertThat(bucketAt(weekBuckets, today.minus(4, ChronoUnit.DAYS)))
                .containsEntry("hits", 0L).containsEntry("misses", 0L).containsEntry("faults", 0L);

        Map<String, Object> month = hitTrendService.trend(project.getId(), "default", Granularity.DAY,
                720, null, null);
        List<Map<String, Object>> monthBuckets = (List<Map<String, Object>>) month.get("buckets");
        assertThat(monthBuckets).hasSize(30);
        assertThat(num(asMap(month.get("totals")), "hits")).isEqualTo(4L);
        assertThat(bucketAt(monthBuckets, today.minus(8, ChronoUnit.DAYS))).containsEntry("hits", 1L);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> bucketAt(List<Map<String, Object>> buckets, Instant t) {
        return buckets.stream()
                .filter(b -> t.toString().equals(b.get("t")))
                .findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static long num(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }

    private InvocationLog seedHit(Project project, String target, String summary, Instant at,
                                  String faultMarker) {
        return seedHit(project, target, summary, at, faultMarker, "default", null);
    }

    private InvocationLog seedHit(Project project, String target, String summary, Instant at,
                                  String faultMarker, String environment, Long ruleId) {
        InvocationLog entry = base(project, environment, target, at);
        entry.setMatched(true);
        // 同一 target 的普通命中与故障行共享一个稳定 rule id，方便断言折叠。
        entry.setRuleId(ruleId != null ? ruleId
                : (long) target.hashCode() * 1000L + project.getId());
        entry.setResponseSummary(summary);
        return logRepository.saveAndFlush(entry);
    }

    private InvocationLog seedMiss(Project project, String path, Instant at) {
        InvocationLog entry = base(project, "default", "GET " + path, at);
        entry.setMatched(false);
        entry.setMissReason("NO_RULE");
        entry.setResponseSummary("404 No mock rule matched");
        return logRepository.saveAndFlush(entry);
    }

    private InvocationLog base(Project project, String environment, String target, Instant at) {
        InvocationLog entry = new InvocationLog();
        entry.setProjectId(project.getId());
        entry.setType("HTTP");
        entry.setEnvironment(environment);
        entry.setTarget(target);
        entry.setHttpMethod("GET");
        entry.setRequestPath(target.startsWith("GET ") ? target.substring(4) : target);
        entry.setDurationMs(3);
        entry.setCreatedAt(at);
        return entry;
    }

    private HttpRuleRequest rule(String name, String path) {
        return new HttpRuleRequest(name, path, "ANY", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, 0, 0, true, null, null, true,
                null, null, null, null, null, (FaultInjection) null);
    }

    private Project project(String code) {
        return projectService.create(new ProjectRequest(code + System.nanoTime(), "trend test", null));
    }
}
