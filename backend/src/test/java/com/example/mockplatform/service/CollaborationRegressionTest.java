package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentAnnotation;
import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.EmergencyRestoreRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Minimal P0-9 regression coverage: HTTP matching/priority, expiry filtering, emergency
 * stop/restore membership and recycle-bin restore semantics.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mocktest;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class CollaborationRegressionTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private AnnotationRuleService annotationRuleService;
    @Autowired
    private CollaborationService collaborationService;
    @Autowired
    private RuleRecycleService recycleService;
    @Autowired
    private ActivityService activityService;
    @Autowired
    private LogService logService;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void requestsWithoutBodyRulesOnlyConsumeTheLogPreview() {
        Project project = project("BODYPROBE");
        httpRuleService.create(project.getId(), httpRequest("probe", "/probe", 0, "{}", null));
        AtomicInteger consumed = new AtomicInteger();
        byte[] payload = "a".repeat(256 * 1024).getBytes(StandardCharsets.UTF_8);

        ResponseEntity<byte[]> response = httpMockService.handle(project.getCode(),
                countingRequest(project, "/probe", payload, consumed));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(consumed.get()).isLessThanOrEqualTo(LogSanitizer.BODY_BYTE_LIMIT + 1);
    }

    @Test
    void bodyRulesReadPastTheLogPreview() {
        Project project = project("BODYFULL");
        httpRuleService.create(project.getId(), new HttpRuleRequest("large", "/large-body", "GET",
                null, null, "CONTAINS", "needle", 200, "application/json",
                "{\"body\":\"hit\"}", null, 0, 0, true, null, null, true, null, null));
        AtomicInteger consumed = new AtomicInteger();
        byte[] payload = ("a".repeat(16 * 1024) + "needle").getBytes(StandardCharsets.UTF_8);

        ResponseEntity<byte[]> response = httpMockService.handle(project.getCode(),
                countingRequest(project, "/large-body", payload, consumed));

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(consumed.get()).isGreaterThan(LogSanitizer.BODY_BYTE_LIMIT);
    }

    @Test
    void pathMatchingSupportsWildcardsAndTrailingSlash() {
        assertThat(HttpMockService.pathMatches("/users/7", "/users/7")).isTrue();
        assertThat(HttpMockService.pathMatches("/users/{id}", "/users/7")).isTrue();
        assertThat(HttpMockService.pathMatches("/users/{id}/", "/users/7")).isTrue();
        assertThat(HttpMockService.pathMatches("/users/*", "/users/7")).isTrue();
        assertThat(HttpMockService.pathMatches("/files/**", "/files/a/b/c")).isTrue();
        assertThat(HttpMockService.pathMatches("/files/**", "/files")).isTrue();
        assertThat(HttpMockService.pathMatches("/users/*", "/users/7/orders")).isFalse();
        assertThat(HttpMockService.pathMatches("/users/7", "/users/8")).isFalse();
    }

    @Test
    void higherPriorityRuleWinsForTheSamePath() throws Exception {
        Project project = project("PRIO");
        httpRuleService.create(project.getId(), httpRequest("low", "/prio/1", 0,
                "{\"winner\":\"low\"}", null));
        httpRuleService.create(project.getId(), httpRequest("high", "/prio/1", 10,
                "{\"winner\":\"high\"}", null));

        mockMvc.perform(get("/mock/" + project.getCode() + "/prio/1")
                        .header("Host", "127.0.0.1").header("X-Mock-Env", "default"))
                .andExpect(status().isOk())
                .andExpect(content().string("{\"winner\":\"high\"}"));
    }

    @Test
    void expiredRulesStopMatchingAndLeaveTheActivePanel() throws Exception {
        Project project = project("EXPIRE");
        httpRuleService.create(project.getId(), httpRequest("live", "/live", 0,
                "{\"ok\":true}", null));
        httpRuleService.create(project.getId(), httpRequest("gone", "/gone", 0,
                "{\"ok\":false}", Instant.now().minusSeconds(60)));

        mockMvc.perform(get("/mock/" + project.getCode() + "/live")
                        .header("Host", "127.0.0.1").header("X-Mock-Env", "default"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/mock/" + project.getCode() + "/gone")
                        .header("Host", "127.0.0.1").header("X-Mock-Env", "default"))
                .andExpect(status().isNotFound());

        Map<String, Object> active = collaborationService.activeRules(project.getId(), null);
        assertThat(active.get("activeCount")).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rules = (List<Map<String, Object>>) active.get("rules");
        assertThat(rules).hasSize(1);
        assertThat(rules.get(0).get("name")).isEqualTo("live");
    }

    @Test
    void emergencyRestoreOnlyReenablesTheStoppedBatch() {
        Project project = project("STOP");
        HttpMockRule a = httpRuleService.create(project.getId(), httpRequest("A", "/a", 0,
                "{}", null));
        HttpMockRule b = httpRuleService.create(project.getId(), httpRequest("B", "/b", 0,
                "{}", null));
        HttpMockRule preDisabled = httpRuleService.create(project.getId(), httpRequest("D", "/d", 0,
                "{}", null));
        httpRuleService.setState(preDisabled.getId(), false, null, "manual disable");

        Map<String, Object> stop = collaborationService.emergencyStop(project.getId(), null);
        assertThat(stop.get("totalDisabled")).isEqualTo(2);

        HttpMockRule postStop = httpRuleService.create(project.getId(), httpRequest("F", "/f", 0,
                "{}", null));

        Map<String, Object> restore = collaborationService.emergencyRestore(project.getId(), null);
        assertThat(restore.get("totalRestored")).isEqualTo(2);
        assertThat(restore.get("skipped")).isEqualTo(0);

        Map<Long, Boolean> state = httpRuleService.list(project.getId(), null).stream()
                .collect(java.util.stream.Collectors.toMap(HttpMockRule::getId, HttpMockRule::isEnabled));
        assertThat(state.get(a.getId())).isTrue();
        assertThat(state.get(b.getId())).isTrue();
        assertThat(state.get(preDisabled.getId())).isFalse();
        assertThat(state.get(postStop.getId())).isTrue();

        Map<String, Object> second = collaborationService.emergencyRestore(project.getId(), null);
        assertThat(second.get("totalRestored")).isEqualTo(0);
        assertThat(activityEvents(project.getId(), ActivityService.ACTION_EMERGENCY_RESTORED))
                .hasSize(1);
    }

    @Test
    void recycleRestoreRecordsRestoredAndKeepsAnnotationProvenance() {
        Project project = project("RECYCLE");
        HttpMockRule original = httpRuleService.create(project.getId(), httpRequest("restore me",
                "/recycle", 0, "{}", null));
        Long itemId = httpRuleService.delete(original.getId());
        Map<String, Object> restored = recycleService.restore(project.getId(), itemId);
        Long restoredId = (Long) restored.get("restoredRuleId");
        assertThat(restoredId).isNotEqualTo(original.getId());
        assertThat(restored.get("restoredAsDisabled")).isEqualTo(false);
        assertThat(httpRuleService.list(project.getId(), null))
                .filteredOn(rule -> rule.getId().equals(restoredId))
                .singleElement()
                .matches(HttpMockRule::isEnabled);

        List<ActivityEvent> restoredEvents = activityEvents(project.getId(), ActivityService.ACTION_RESTORED);
        assertThat(restoredEvents).anyMatch(event -> restoredId.equals(event.getResourceId()));
        assertThat(activityEvents(project.getId(), ActivityService.ACTION_CREATED))
                .noneMatch(event -> restoredId.equals(event.getResourceId()));

        MethodMockRule draft = reportAnnotation(project);
        Long methodItemId = methodRuleService.delete(draft.getId());
        Map<String, Object> methodRestored = recycleService.restore(project.getId(), methodItemId);
        Long methodRestoredId = (Long) methodRestored.get("restoredRuleId");
        MethodMockRule after = methodRuleService.list(project.getId(), "default").stream()
                .filter(rule -> rule.getId().equals(methodRestoredId))
                .findFirst().orElseThrow();
        assertThat(after.getSource()).isEqualTo("ANNOTATION");
        assertThat(after.getAnnotationKey()).isEqualTo(draft.getAnnotationKey());
        assertThat(after.getAgentId()).isEqualTo("test-agent");
    }

    @Test
    void expiredRecycleSnapshotRestoresAsDisabled() {
        Project project = project("RECYCLEEXP");
        HttpMockRule expired = httpRuleService.create(project.getId(), httpRequest("expired",
                "/expired-recycle", 0, "{}", Instant.now().minusSeconds(60)));
        Long itemId = httpRuleService.delete(expired.getId());
        Map<String, Object> restored = recycleService.restore(project.getId(), itemId);
        Long restoredId = (Long) restored.get("restoredRuleId");
        assertThat(restored.get("restoredAsDisabled")).isEqualTo(true);
        assertThat(restored.get("message")).asString().contains("已过期");
        assertThat(httpRuleService.list(project.getId(), null))
                .filteredOn(rule -> rule.getId().equals(restoredId))
                .singleElement()
                .matches(rule -> !rule.isEnabled());
    }

    @Test
    void historicalEmergencyStopWithoutRuleIdsOffersConfirmedBatchRestore() {
        Project project = project("LEGACYSTOP");
        Long environmentId = projectService.ensureDefaultEnvironment(project.getId()).getId();
        HttpMockRule stopped = httpRuleService.create(project.getId(), httpRequest("A", "/legacy-a", 0,
                "{}", null));
        HttpMockRule live = httpRuleService.create(project.getId(), httpRequest("B", "/legacy-b", 0,
                "{}", null));
        httpRuleService.setState(stopped.getId(), false, null, "manual disable");
        activityService.record(project.getId(), environmentId,
                ActivityService.ACTION_EMERGENCY_STOP, "ENVIRONMENT", environmentId, "default",
                "历史应急全停：停用 3 条 Mock", Map.of("totalDisabled", 3));

        Map<String, Object> active = collaborationService.activeRules(project.getId(), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> last = (Map<String, Object>) active.get("lastEmergencyStop");
        assertThat(last).isNotNull();
        assertThat(last.get("tracked")).isEqualTo(false);
        assertThat(last.get("restoreableCount")).isEqualTo(0);
        assertThat(last.get("stoppedTotal")).isEqualTo(3);
        // The legacy stop infers a confirmable candidate list instead of dead-ending: only rules that
        // are still disabled and were last touched before the stop qualify.
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) last.get("candidates");
        assertThat(candidates).singleElement()
                .matches(row -> "HTTP".equals(row.get("type")) && stopped.getId().equals(row.get("ruleId")));
        assertThat(last.get("candidatesCount")).isEqualTo(1);

        // Without an explicit confirmation the recorded-batch path still restores nothing.
        Map<String, Object> restore = collaborationService.emergencyRestore(project.getId(), null);
        assertThat(restore.get("totalRestored")).isEqualTo(0);
        assertThat(restore.get("stoppedTotal")).isEqualTo(3);

        // The confirmed list revives exactly the checked rule; an already-enabled id is skipped,
        // not silently counted, and the activity records the manual batch provenance.
        Map<String, Object> confirmed = collaborationService.emergencyRestore(project.getId(), null,
                new EmergencyRestoreRequest(List.of(stopped.getId(), live.getId()), List.of()));
        assertThat(confirmed.get("totalRestored")).isEqualTo(1);
        assertThat(confirmed.get("restoredHttp")).isEqualTo(1);
        assertThat(confirmed.get("skipped")).isEqualTo(1);
        assertThat(confirmed.get("manualBatch")).isEqualTo(true);
        Map<Long, Boolean> state = httpRuleService.list(project.getId(), null).stream()
                .collect(java.util.stream.Collectors.toMap(HttpMockRule::getId, HttpMockRule::isEnabled));
        assertThat(state.get(stopped.getId())).isTrue();
        assertThat(state.get(live.getId())).isTrue();
        List<ActivityEvent> restoredEvents =
                activityEvents(project.getId(), ActivityService.ACTION_EMERGENCY_RESTORED);
        assertThat(restoredEvents).hasSize(1);
        assertThat(restoredEvents.get(0).getDetail()).contains("manualBatch");
    }

    @Test
    void newEmergencyStopIsTrackedForBatchRestore() {
        Project project = project("TRACKEDSTOP");
        httpRuleService.create(project.getId(), httpRequest("tracked", "/tracked", 0, "{}", null));

        collaborationService.emergencyStop(project.getId(), null);

        Map<String, Object> active = collaborationService.activeRules(project.getId(), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> last = (Map<String, Object>) active.get("lastEmergencyStop");
        assertThat(last).isNotNull();
        assertThat(last.get("tracked")).isEqualTo(true);
        assertThat(last.get("restoreableCount")).isEqualTo(1);
    }

    @Test
    void legacyCandidatePagesCoverEverythingBeyondThePerCategoryPreview() throws InterruptedException {
        Project project = project("CANDPAGE");
        Long environmentId = projectService.ensureDefaultEnvironment(project.getId()).getId();
        List<Long> httpIds = new java.util.ArrayList<>();
        for (int i = 0; i < 55; i++) {
            HttpMockRule rule = httpRuleService.create(project.getId(),
                    httpRequest("cand-" + i, "/cand-" + i, 0, "{}", null));
            httpRuleService.setState(rule.getId(), false, null, "stopped before the legacy stop");
            httpIds.add(rule.getId());
        }
        methodRuleService.create(project.getId(), new MethodRuleRequest("com.example.CandProbe", "load",
                "NONE", null, "\"ok\"", 0, false, environmentId, null, null, true, null, null));
        HttpMockRule late = httpRuleService.create(project.getId(),
                httpRequest("late", "/cand-late", 0, "{}", null));

        activityService.record(project.getId(), environmentId,
                ActivityService.ACTION_EMERGENCY_STOP, "ENVIRONMENT", environmentId, "default",
                "历史应急全停", Map.of("totalDisabled", 56));
        // Outside the 500 ms stop tolerance: a rule disabled after the stop never becomes a candidate.
        Thread.sleep(700);
        httpRuleService.setState(late.getId(), false, null, "disabled after the stop");

        Map<String, Object> active = collaborationService.activeRules(project.getId(), null);
        @SuppressWarnings("unchecked")
        Map<String, Object> last = (Map<String, Object>) active.get("lastEmergencyStop");
        assertThat(last.get("tracked")).isEqualTo(false);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> preview = (List<Map<String, Object>>) last.get("candidates");
        // Preview keeps the old per-category cap: 50 HTTP + 1 METHOD of 56 qualifying rules.
        assertThat(preview).hasSize(51);
        assertThat(last.get("candidatesTotal")).isEqualTo(56);
        assertThat(last.get("candidatesHttpTotal")).isEqualTo(55L);
        assertThat(last.get("candidatesMethodTotal")).isEqualTo(1L);
        assertThat(last.get("candidatesTruncated")).isEqualTo(true);

        Map<String, Object> first = collaborationService.emergencyCandidates(project.getId(), null, 0, 20);
        assertThat(first.get("totalElements")).isEqualTo(56);
        assertThat(first.get("httpTotal")).isEqualTo(55L);
        assertThat(first.get("methodTotal")).isEqualTo(1L);
        assertThat((List<?>) first.get("content")).hasSize(20);

        java.util.Set<Object> seen = new java.util.LinkedHashSet<>();
        for (int page = 0; page < 3; page++) {
            Map<String, Object> chunk = collaborationService.emergencyCandidates(project.getId(), null, page, 20);
            assertThat(chunk.get("page")).isEqualTo(page);
            for (Map<String, Object> row : (List<Map<String, Object>>) chunk.get("content")) {
                assertThat(seen.add(row.get("type") + "#" + row.get("ruleId"))).isTrue();
            }
        }
        assertThat(seen).hasSize(56);
        assertThat(seen).noneMatch(key -> key.equals("HTTP#" + late.getId()));

        assertThatThrownBy(() -> collaborationService.emergencyCandidates(project.getId(), null, -1, 20))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> collaborationService.emergencyCandidates(project.getId(), null, 0, 500))
                .isInstanceOf(IllegalArgumentException.class);

        // Tracked (post-upgrade) stops carry exact membership, so the candidate pages stay empty.
        Project tracked = project("CANDTRACKED");
        httpRuleService.create(tracked.getId(), httpRequest("t", "/tracked-cand", 0, "{}", null));
        collaborationService.emergencyStop(tracked.getId(), null);
        Map<String, Object> trackedPage = collaborationService.emergencyCandidates(tracked.getId(), null, 0, 50);
        assertThat(trackedPage.get("tracked")).isEqualTo(true);
        assertThat((List<?>) trackedPage.get("content")).isEmpty();
        assertThat(trackedPage.get("totalElements")).isEqualTo(0);

        // Confirming the full (beyond-preview) id list restores everything the pages revealed.
        Map<String, Object> confirmed = collaborationService.emergencyRestore(project.getId(), null,
                new EmergencyRestoreRequest(httpIds, List.of()));
        assertThat(confirmed.get("restoredHttp")).isEqualTo(55);
    }

    @Test
    void logExportReturnsCsvForTheCurrentFilters() throws Exception {
        Project project = project("LOGEXPORT");
        logService.recordDetailed(project.getId(), "default", "HTTP", "GET /orders,a", true,
                7L, "say \"hi\"", null, "query q=1", "Accept: */*", null,
                "200 OK", 12, "GET", "/orders,a", "q=1", null);
        logService.record(project.getId(), "default", "METHOD", "Probe#call", false,
                null, null, "NO_RULE", "arg=1", null, null, "real method", 4);

        mockMvc.perform(get("/api/projects/{projectId}/logs/export", project.getId())
                        .header("Host", "127.0.0.1")
                        .param("type", "HTTP")
                        .param("environment", "default"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/csv")))
                .andExpect(header().string("X-Export-Count", "1"))
                .andExpect(header().string("X-Export-Truncated", "false"))
                .andExpect(content().string(containsString("\"GET /orders,a\"")))
                .andExpect(content().string(containsString("\"say \"\"hi\"\"\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        containsString("Probe#call"))));
    }

    @Test
    void activityExportHonorsActionAndDateFilters() throws Exception {
        Project project = project("ACTEXPORT");
        Long environmentId = projectService.ensureDefaultEnvironment(project.getId()).getId();
        activityService.record(project.getId(), environmentId, ActivityService.ACTION_CREATED,
                "HTTP_RULE", 1L, "rule,one", "created,first", Map.of("path", "/orders,a"));
        activityService.record(project.getId(), environmentId, ActivityService.ACTION_DISABLED,
                "HTTP_RULE", 1L, "rule,one", "=disabled", Map.of("reason", "maintenance"));
        Instant now = Instant.now();

        mockMvc.perform(get("/api/projects/{projectId}/activity/export", project.getId())
                        .header("Host", "127.0.0.1")
                        .param("action", "CREATED")
                        .param("from", now.minusSeconds(60).toString())
                        .param("to", now.plusSeconds(60).toString()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", containsString("text/csv")))
                .andExpect(header().string("X-Export-Count", "1"))
                .andExpect(header().string("X-Export-Truncated", "false"))
                .andExpect(content().string(containsString("\"created,first\"")))
                .andExpect(content().string(containsString("\"rule,one\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("=disabled"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        containsString(ActivityService.ACTION_DISABLED))));

        mockMvc.perform(get("/api/projects/{projectId}/activity", project.getId())
                        .header("Host", "127.0.0.1")
                        .param("from", now.plusSeconds(120).toString()))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.totalElements").value(0));
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }

    private MockHttpServletRequest countingRequest(Project project, String path, byte[] payload,
                                                   AtomicInteger consumed) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/mock/" + project.getCode() + path) {
            private final ByteArrayInputStream source = new ByteArrayInputStream(payload);

            @Override
            public ServletInputStream getInputStream() {
                return new ServletInputStream() {
                    @Override
                    public int read() {
                        int value = source.read();
                        if (value >= 0) {
                            consumed.incrementAndGet();
                        }
                        return value;
                    }

                    @Override
                    public int read(byte[] buffer, int offset, int length) {
                        int read = source.read(buffer, offset, length);
                        if (read > 0) {
                            consumed.addAndGet(read);
                        }
                        return read;
                    }

                    @Override
                    public boolean isFinished() {
                        return source.available() == 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                        // Synchronous test stream; listeners are not used.
                    }
                };
            }
        };
        request.setContent(payload);
        request.setContentType("application/json");
        request.addHeader("X-Mock-Env", "default");
        return request;
    }

    private HttpRuleRequest httpRequest(String name, String path, int priority,
                                        String responseBody, Instant expiresAt) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", responseBody, null, 0, priority, true, null,
                expiresAt, expiresAt == null, null, null);
    }

    private MethodMockRule reportAnnotation(Project project) {
        annotationRuleService.report(project, new AgentAnnotationReport(project.getCode(),
                "test-agent", "default", List.of(new AgentAnnotation(
                "com.example.RegressionProbe", "annotated",
                "com.example.RegressionProbe#annotated()", List.of(),
                "java.lang.String", "\"probe\""))));
        return methodRuleService.list(project.getId(), "default").stream()
                .filter(rule -> "ANNOTATION".equals(rule.getSource()))
                .findFirst().orElseThrow();
    }

    private List<ActivityEvent> activityEvents(Long projectId, String action) {
        Page<ActivityEvent> page = activityService.list(projectId, null, null, action, null, 0, 50);
        return page.getContent();
    }
}
