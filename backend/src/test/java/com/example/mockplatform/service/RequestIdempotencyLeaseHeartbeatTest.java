package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A rule delay longer than the claim lease must not allow a duplicate request to take the claim
 * over. The heartbeat keeps the lease alive while the owner sleeps outside the transaction, so the
 * duplicate waits and then replays the single execution.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:idemheartbeat;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.idempotency.wait-seconds=8",
        "mock.idempotency.lease-seconds=1",
        "mock.idempotency.heartbeat-seconds=0.2"
})
class RequestIdempotencyLeaseHeartbeatTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;

    @Test
    void heartbeatKeepsLeaseAliveDuringALongDelay() throws Exception {
        Project project = project("IDEMHEARTBEAT");
        httpRuleService.create(project.getId(), rule("/slow", 2500));
        String key = "heartbeat-" + System.nanoTime();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<byte[]>> first = pool.submit(() -> hit(project, "/slow", key));
            // Longer than the 1s lease but well inside the 2.5s delay.
            Thread.sleep(1200);
            Future<ResponseEntity<byte[]>> duplicate = pool.submit(() -> hit(project, "/slow", key));

            ResponseEntity<byte[]> firstResponse = first.get(15, TimeUnit.SECONDS);
            ResponseEntity<byte[]> duplicateResponse = duplicate.get(15, TimeUnit.SECONDS);

            assertThat(firstResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(firstResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.REPLAY_HEADER)).isNull();
            assertThat(firstResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.ATTEMPT_HEADER)).isEqualTo("1");

            assertThat(duplicateResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(duplicateResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.REPLAY_HEADER)).isEqualTo("true");
            assertThat(duplicateResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.ATTEMPT_HEADER)).isEqualTo("1");
            assertThat(text(duplicateResponse)).isEqualTo(text(firstResponse));
            assertThat(logService.query(project.getId(), "HTTP", null, null, null, 0, 10)
                    .getTotalElements()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest rule(String path, int delayMs) {
        return new HttpRuleRequest("idem-" + path, path, "POST", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, delayMs, 0, true, null, null, true,
                null, null);
    }

    private ResponseEntity<byte[]> hit(Project project, String path, String key) {
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest("POST",
                        "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        request.setContentType("application/json");
        request.setContent("{\"n\":1}".getBytes(StandardCharsets.UTF_8));
        request.addHeader(RequestIdempotencyService.IDEMPOTENCY_KEY_HEADER, key);
        return httpMockService.handle(project.getCode(), request);
    }

    private String text(ResponseEntity<byte[]> response) {
        return response.getBody() == null ? ""
                : new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
