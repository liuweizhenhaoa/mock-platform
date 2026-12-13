package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RequestIdempotency;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.RequestIdempotencyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * The claim completion and its invocation log share one transaction. When the log cannot be
 * written the completion must roll back too, so a retry cannot be mistaken for a completed
 * request and replay a response that was never durably recorded.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:idematomic;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class RequestIdempotencyAtomicityIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private RequestIdempotencyRepository idempotencyRepository;
    @MockBean
    private InvocationLogRepository logRepository;

    @Test
    void logFailureRollsBackCompletionAndRetryTakesOver() {
        Project project = projectService.create(new ProjectRequest(
                "IDEMATOMIC" + System.nanoTime(), "atomicity test", null));
        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "atomic", "/orders", "POST", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, 0, 0, true, null, null, true,
                null, null));
        String environment = projectService.ensureDefaultEnvironment(project.getId()).getCode();
        String key = "atomic-" + System.nanoTime();

        doThrow(new IllegalStateException("log store unavailable"))
                .when(logRepository).save(any(InvocationLog.class));

        assertThatThrownBy(() -> hit(project, key))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("log store unavailable");

        RequestIdempotency afterFailure = idempotencyRepository
                .findByProjectIdAndEnvironmentAndIdemKey(project.getId(), environment, key)
                .orElseThrow();
        assertThat(afterFailure.isCompleted()).isFalse();
        assertThat(afterFailure.getResponseStatus()).isNull();
        assertThat(afterFailure.getLeaseExpiresAt()).isBefore(java.time.Instant.now());

        reset(logRepository);
        ResponseEntity<byte[]> retried = hit(project, key);

        assertThat(retried.getStatusCode().value()).isEqualTo(200);
        assertThat(retried.getHeaders().getFirst(RequestIdempotencyService.ATTEMPT_HEADER))
                .isEqualTo("2");
        RequestIdempotency completed = idempotencyRepository
                .findByProjectIdAndEnvironmentAndIdemKey(project.getId(), environment, key)
                .orElseThrow();
        assertThat(completed.isCompleted()).isTrue();
        assertThat(completed.getAttempt()).isEqualTo(2);
    }

    private ResponseEntity<byte[]> hit(Project project, String key) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST",
                "/mock/" + project.getCode() + "/orders");
        request.addHeader("X-Mock-Env", "default");
        request.setContentType("application/json");
        request.setContent("{\"n\":1}".getBytes(StandardCharsets.UTF_8));
        request.addHeader(RequestIdempotencyService.IDEMPOTENCY_KEY_HEADER, key);
        return httpMockService.handle(project.getCode(), request);
    }
}
