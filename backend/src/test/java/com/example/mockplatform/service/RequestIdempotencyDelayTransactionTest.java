package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Project;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The idempotent dispatch (including rule delay) must run outside any transaction. With a long
 * lease and no heartbeat during the measurement window, the single delayed request must leave the
 * pool with zero checked-out connections. Completion and its log still commit atomically.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:idemdelay;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.idempotency.wait-seconds=8",
        "mock.idempotency.lease-seconds=60",
        "mock.idempotency.heartbeat-seconds=30"
})
class RequestIdempotencyDelayTransactionTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private DataSource dataSource;

    @Test
    void delayRunsWithoutHoldingADatabaseConnection() throws Exception {
        Project project = project("IDEMDELAY");
        httpRuleService.create(project.getId(), rule("/slow", 2000));
        String key = "delay-" + System.nanoTime();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResponseEntity<byte[]>> first = pool.submit(() -> hit(project, "/slow", key));
            Thread.sleep(400);

            // The owner is sleeping in delayMs: it must not hold a connection or transaction.
            HikariDataSource hikari = (HikariDataSource) dataSource;
            int maxActive = 0;
            int maxWaiting = 0;
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (System.nanoTime() < until) {
                maxActive = Math.max(maxActive, hikari.getHikariPoolMXBean().getActiveConnections());
                maxWaiting = Math.max(maxWaiting, hikari.getHikariPoolMXBean().getThreadsAwaitingConnection());
                Thread.sleep(50);
            }
            assertThat(maxActive).isZero();
            assertThat(maxWaiting).isZero();

            ResponseEntity<byte[]> firstResponse = first.get(15, TimeUnit.SECONDS);
            assertThat(firstResponse.getStatusCode().value()).isEqualTo(200);
            assertThat(firstResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.REPLAY_HEADER)).isNull();
            assertThat(firstResponse.getHeaders()
                    .getFirst(RequestIdempotencyService.ATTEMPT_HEADER)).isEqualTo("1");

            ResponseEntity<byte[]> second = hit(project, "/slow", key);
            assertThat(second.getHeaders()
                    .getFirst(RequestIdempotencyService.REPLAY_HEADER)).isEqualTo("true");
            assertThat(text(second)).isEqualTo(text(firstResponse));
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
