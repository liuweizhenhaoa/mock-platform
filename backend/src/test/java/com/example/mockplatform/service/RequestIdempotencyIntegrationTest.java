package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.LogRetentionRun;
import com.example.mockplatform.entity.RequestIdempotency;
import com.example.mockplatform.repository.RequestIdempotencyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Request-level idempotency is opt-in: a request without Idempotency-Key follows
 * the old path, while a keyed request is claimed before rules run. Duplicates
 * replay the stored response and never write a second invocation log.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:idempotency;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "MOCK_INSTANCE_ID=idem-test-node",
        "mock.idempotency.wait-seconds=5"
})
@AutoConfigureMockMvc
class RequestIdempotencyIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private RequestIdempotencyService idempotencyService;
    @Autowired
    private RequestIdempotencyRepository idempotencyRepository;
    @Autowired
    private LogRetentionService retentionService;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void requestsWithoutKeyKeepTheOriginalPath() {
        Project project = project("IDEMNOKEY");
        httpRuleService.create(project.getId(), rule("/orders"));

        ResponseEntity<byte[]> first = hit(project, "/orders", null, "{\"n\":1}");
        ResponseEntity<byte[]> second = hit(project, "/orders", null, "{\"n\":1}");

        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(first.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER)).isNull();
        assertThat(second.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER)).isNull();
        assertThat(httpLogs(project)).isEqualTo(2);
    }

    @Test
    void duplicateKeyReplaysStoredResponseWithoutSecondSideEffect() {
        Project project = project("IDEMDUP");
        httpRuleService.create(project.getId(), rule("/orders"));
        String key = "dup-" + System.nanoTime();

        ResponseEntity<byte[]> first = hit(project, "/orders", key, "{\"n\":1}");
        ResponseEntity<byte[]> second = hit(project, "/orders", key, "{\"n\":1}");

        assertThat(first.getStatusCode().value()).isEqualTo(200);
        assertThat(second.getStatusCode().value()).isEqualTo(200);
        assertThat(text(second)).isEqualTo(text(first));
        assertThat(second.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER))
                .isEqualTo("true");
        assertThat(second.getHeaders().getFirst(RequestIdempotencyService.ATTEMPT_HEADER))
                .isEqualTo("1");
        assertThat(second.getHeaders().getFirst("X-Mock-Trace-Id"))
                .isEqualTo(first.getHeaders().getFirst("X-Mock-Trace-Id"));
        assertThat(httpLogs(project)).isEqualTo(1);
    }

    @Test
    void sameKeyWithDifferentRequestIsAConflict() {
        Project project = project("IDEMCONFLICT");
        httpRuleService.create(project.getId(), rule("/orders"));
        String key = "conflict-" + System.nanoTime();

        assertThat(hit(project, "/orders", key, "{\"n\":1}").getStatusCode().value())
                .isEqualTo(200);
        ResponseEntity<byte[]> conflict = hit(project, "/orders", key, "{\"n\":2}");

        assertThat(conflict.getStatusCode().value()).isEqualTo(409);
        assertThat(text(conflict)).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(httpLogs(project)).isEqualTo(1);
    }

    @Test
    void expiredLeaseIsTakenOverInPlaceAndAttemptIncrements() {
        Project project = project("IDEMTAKE");
        httpRuleService.create(project.getId(), rule("/orders"));
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "takeover-" + System.nanoTime();
        String fingerprint = idempotencyService.fingerprint("POST", "/orders", null,
                "application/json", 7, "{\"n\":1}".getBytes(StandardCharsets.UTF_8));

        RequestIdempotencyService.AcquireResult original = idempotencyService.acquire(
                project.getId(), environment, key, fingerprint);
        assertThat(original.status()).isEqualTo(RequestIdempotencyService.Status.OWNED);

        RequestIdempotency claim = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        claim.setLeaseExpiresAt(Instant.now().minusSeconds(30));
        idempotencyRepository.saveAndFlush(claim);

        ResponseEntity<byte[]> response = hit(project, "/orders", key, "{\"n\":1}");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(RequestIdempotencyService.ATTEMPT_HEADER))
                .isEqualTo("2");
        RequestIdempotency taken = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        assertThat(taken.getAttempt()).isEqualTo(2);
        assertThat(taken.isCompleted()).isTrue();
        assertThat(httpLogs(project)).isEqualTo(1);
    }

    @Test
    void retentionKeepsLiveClaimsAndReplayUntilTheirTtlExpires() {
        Project project = project("IDEMKEEP");
        httpRuleService.create(project.getId(), rule("/orders"));
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "keep-" + System.nanoTime();

        ResponseEntity<byte[]> first = hit(project, "/orders", key, "{\"n\":1}");
        assertThat(first.getStatusCode().value()).isEqualTo(200);

        LogRetentionRun pass = retentionService.cleanup(Instant.now(), 90, 100, 24,
                LogRetentionRun.TRIGGER_MANUAL);
        assertThat(pass.getDeletedIdempotencyCount()).isZero();
        assertThat(idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key)).isPresent();

        ResponseEntity<byte[]> replay = hit(project, "/orders", key, "{\"n\":1}");
        assertThat(replay.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER))
                .isEqualTo("true");
        assertThat(httpLogs(project)).isEqualTo(1);

        RequestIdempotency expired = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        expired.setExpiresAt(Instant.now().minusSeconds(1));
        idempotencyRepository.saveAndFlush(expired);

        LogRetentionRun pruned = retentionService.cleanup(Instant.now(), 90, 100, 24,
                LogRetentionRun.TRIGGER_MANUAL);
        assertThat(pruned.getDeletedIdempotencyCount()).isEqualTo(1L);
        assertThat(idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key)).isEmpty();

        ResponseEntity<byte[]> fresh = hit(project, "/orders", key, "{\"n\":1}");
        assertThat(fresh.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER)).isNull();
        assertThat(httpLogs(project)).isEqualTo(2);
    }

    @Test
    void concurrentSameKeyExecutesOnceAndOthersReplay() throws Exception {
        Project project = project("IDEMRACE");
        httpRuleService.create(project.getId(), rule("/slow", 350));
        String key = "race-" + System.nanoTime();

        int callers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        List<Callable<ResponseEntity<byte[]>>> tasks = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            tasks.add(() -> {
                start.await(5, TimeUnit.SECONDS);
                return hit(project, "/slow", key, "{\"n\":1}");
            });
        }
        List<Future<ResponseEntity<byte[]>>> futures = new ArrayList<>();
        for (Callable<ResponseEntity<byte[]>> task : tasks) {
            futures.add(pool.submit(task));
        }
        start.countDown();
        int executed = 0;
        int replayed = 0;
        for (Future<ResponseEntity<byte[]>> future : futures) {
            ResponseEntity<byte[]> response = future.get(20, TimeUnit.SECONDS);
            assertThat(response.getStatusCode().value()).isEqualTo(200);
            if ("true".equals(response.getHeaders()
                    .getFirst(RequestIdempotencyService.REPLAY_HEADER))) {
                replayed++;
            } else {
                executed++;
            }
        }
        pool.shutdownNow();

        assertThat(executed).isEqualTo(1);
        assertThat(replayed).isEqualTo(callers - 1);
        assertThat(httpLogs(project)).isEqualTo(1);
    }

    @Test
    void largeResponseAboveVarcharBoundaryIsStoredAndReplayedInFull() {
        Project project = project("IDEMBIG");
        String body = "0123456789abcdef".repeat(2500);
        httpRuleService.create(project.getId(), ruleWithBody("/big", body));
        String key = "big-" + System.nanoTime();

        ResponseEntity<byte[]> first = hit(project, "/big", key, "{\"n\":1}");
        ResponseEntity<byte[]> second = hit(project, "/big", key, "{\"n\":1}");

        assertThat(text(first)).isEqualTo(body).hasSize(40000);
        assertThat(text(second)).isEqualTo(body);
        assertThat(second.getHeaders().getFirst(RequestIdempotencyService.REPLAY_HEADER))
                .isEqualTo("true");
        assertThat(httpLogs(project)).isEqualTo(1);
        RequestIdempotency claim = idempotencyRepository
                .findByProjectIdAndEnvironmentAndIdemKey(project.getId(), "default", key)
                .orElseThrow();
        assertThat(claim.getResponseBody()).hasSize(40000);
    }

    @Test
    void claimsRecordOwnerAndFilterByInstance() throws Exception {
        Project project = project("IDEMNODE");
        httpRuleService.create(project.getId(), rule("/orders"));
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "node-" + System.nanoTime();
        String fingerprint = idempotencyService.fingerprint("POST", "/orders", null,
                "application/json", 7, "{\"n\":1}".getBytes(StandardCharsets.UTF_8));

        RequestIdempotencyService.AcquireResult acquired = idempotencyService.acquire(
                project.getId(), environment, key, fingerprint);
        assertThat(acquired.status()).isEqualTo(RequestIdempotencyService.Status.OWNED);

        RequestIdempotency claim = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        assertThat(claim.getInstanceId()).isEqualTo("idem-test-node");
        assertThat(idempotencyService.claims("idem-test-node", 50))
                .extracting(RequestIdempotencyService.ClaimView::id)
                .contains(claim.getId());
        assertThat(idempotencyService.claims("other-node", 50))
                .extracting(RequestIdempotencyService.ClaimView::id)
                .doesNotContain(claim.getId());

        mockMvc.perform(get("/api/maintenance/idempotency/claims")
                        .header("Host", "127.0.0.1")
                        .param("instanceId", "idem-test-node")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].instanceId").value("idem-test-node"))
                .andExpect(jsonPath("$[0].idemKey").doesNotExist());
    }

    @Test
    void takeoverRewritesTheClaimInstance() {
        Project project = project("IDEMNODETAKE");
        httpRuleService.create(project.getId(), rule("/orders"));
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "node-take-" + System.nanoTime();
        String fingerprint = idempotencyService.fingerprint("POST", "/orders", null,
                "application/json", 7, "{\"n\":1}".getBytes(StandardCharsets.UTF_8));

        RequestIdempotencyService.AcquireResult acquired = idempotencyService.acquire(
                project.getId(), environment, key, fingerprint);
        assertThat(acquired.status()).isEqualTo(RequestIdempotencyService.Status.OWNED);
        RequestIdempotency claim = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        claim.setInstanceId("old-node");
        claim.setLeaseExpiresAt(Instant.now().minusSeconds(30));
        idempotencyRepository.saveAndFlush(claim);

        ResponseEntity<byte[]> response = hit(project, "/orders", key, "{\"n\":1}");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        RequestIdempotency taken = idempotencyRepository
                .findByProjectIdAndEnvironmentAndIdemKey(project.getId(), environment, key)
                .orElseThrow();
        assertThat(taken.getAttempt()).isEqualTo(2);
        assertThat(taken.getInstanceId()).isEqualTo("idem-test-node");
        assertThat(taken.isCompleted()).isTrue();
    }

    @Test
    void completionRewritesTheClaimInstance() {
        Project project = project("IDEMNODEDONE");
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "node-done-" + System.nanoTime();
        String fingerprint = idempotencyService.fingerprint("POST", "/orders", null,
                "application/json", 7, "{\"n\":1}".getBytes(StandardCharsets.UTF_8));

        RequestIdempotencyService.AcquireResult acquired = idempotencyService.acquire(
                project.getId(), environment, key, fingerprint);
        assertThat(acquired.status()).isEqualTo(RequestIdempotencyService.Status.OWNED);
        RequestIdempotency claim = idempotencyRepository.findByProjectIdAndEnvironmentAndIdemKey(
                project.getId(), environment, key).orElseThrow();
        claim.setInstanceId(null);
        idempotencyRepository.saveAndFlush(claim);

        boolean completed = idempotencyService.complete(acquired.claim(),
                ResponseEntity.ok("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));

        assertThat(completed).isTrue();
        RequestIdempotency done = idempotencyRepository
                .findByProjectIdAndEnvironmentAndIdemKey(project.getId(), environment, key)
                .orElseThrow();
        assertThat(done.getInstanceId()).isEqualTo("idem-test-node");
        assertThat(done.isCompleted()).isTrue();
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest rule(String path) {
        return rule(path, 0);
    }

    private HttpRuleRequest rule(String path, int delayMs) {
        return new HttpRuleRequest("idem-" + path, path, "POST", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, delayMs, 0, true, null, null, true,
                null, null);
    }

    private HttpRuleRequest ruleWithBody(String path, String responseBody) {
        return new HttpRuleRequest("idem-" + path, path, "POST", null, null, "NONE", null, 200,
                "text/plain", responseBody, null, 0, 0, true, null, null, true,
                null, null);
    }

    private ResponseEntity<byte[]> hit(Project project, String path, String key, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        request.setContentType("application/json");
        request.setContent(body.getBytes(StandardCharsets.UTF_8));
        if (key != null) {
            request.addHeader(RequestIdempotencyService.IDEMPOTENCY_KEY_HEADER, key);
        }
        return httpMockService.handle(project.getCode(), request);
    }

    private long httpLogs(Project project) {
        return logService.query(project.getId(), "HTTP", null, null, null, 0, 200)
                .getTotalElements();
    }

    private String text(ResponseEntity<byte[]> response) {
        return response.getBody() == null ? ""
                : new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
