package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A mock response body larger than 4 MB must survive persistence and be returned in full. Only
 * diagnostics (request summary, response summary, request body preview) stay truncated.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:large-http-response;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class LargeHttpResponseIntegrationTest {

    private static final int LARGE_SIZE = 4 * 1024 * 1024 + 4096;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private com.example.mockplatform.repository.HttpMockRuleRepository ruleRepository;

    @Test
    void responseBodiesAboveFourMegabytesAreStoredAndReturnedInFull() {
        Project project = projectService.create(
                new ProjectRequest("LARGE" + System.nanoTime(), "large response test", null));
        String largeBody = "{\"payload\":\"" + "a".repeat(LARGE_SIZE) + "\"}";

        HttpMockRule created = httpRuleService.create(project.getId(),
                new HttpRuleRequest("large", "/large", "GET", null, null, "NONE", null, 200,
                        "application/json", largeBody, null, 0, 0, true, null, null, true,
                        null, null));

        HttpMockRule reloaded = ruleRepository.findById(created.getId()).orElseThrow();
        assertThat(reloaded.getResponseBody()).hasSize(largeBody.length());
        assertThat(reloaded.getResponseBody()).isEqualTo(largeBody);

        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/mock/" + project.getCode() + "/large");
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Mock-Env", "default");
        ResponseEntity<byte[]> response = httpMockService.handle(project.getCode(), request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).hasSize(largeBody.getBytes(StandardCharsets.UTF_8).length);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).isEqualTo(largeBody);
        assertThat(response.getHeaders().getFirst("X-Mock-Result")).isEqualTo("HIT");

        String traceId = response.getHeaders().getFirst("X-Mock-Trace-Id");
        InvocationLog log = logService.query(project.getId(), "HTTP", true, null, traceId, 0, 20)
                .getContent().get(0);
        // Logs are diagnostics: the summary keeps a preview, never the full megabyte payload.
        // "200 " + 1000 chars + "...[truncated]" = 1018; the full megabyte payload is not logged.
        assertThat(log.getResponseSummary()).hasSizeLessThanOrEqualTo(1018);
        assertThat(log.getResponseSummary()).endsWith("...[truncated]");
    }
}
