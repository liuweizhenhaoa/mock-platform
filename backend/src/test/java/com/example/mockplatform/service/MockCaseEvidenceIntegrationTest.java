package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Case is an ordinary rule whose condition is the SDK's internal {@code X-Mock-Case} marker, so no
 * backend entity is introduced. What the backend must guarantee is the evidence: a hit answers with the
 * Case it actually used, and never with the Case the browser merely asked for.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mockcase-evidence;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class MockCaseEvidenceIntegrationTest {

    private static final String CASE_HEADER = MockClientConfigService.CASE_HEADER;

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void onlyTheRuleThatReadsTheMarkerEchoesItsCase() {
        Project project = project("CASEECHO");
        HttpMockRule fallback = create(project, rule("pay-default", "/pay", "POST", Map.of(), 200,
                "{\"body\":\"default\"}", 10));
        HttpMockRule declined = create(project, rule("pay-declined", "/pay", "POST",
                Map.of(CASE_HEADER, "declined"), 200, "{\"body\":\"declined\"}", 20));

        ResponseEntity<byte[]> plain = hit(project, "POST", "/pay", null);
        assertThat(body(plain)).contains("default");
        assertThat(plain.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(fallback.getId()));
        assertThat(plain.getHeaders().getFirst(CASE_HEADER)).isNull();

        ResponseEntity<byte[]> switched = hit(project, "POST", "/pay", "declined");
        assertThat(body(switched)).contains("declined");
        assertThat(switched.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(declined.getId()));
        assertThat(switched.getHeaders().getFirst(CASE_HEADER)).isEqualTo("declined");
        assertThat(switched.getHeaders().getFirst("X-Mock-Result")).isEqualTo("HIT");
    }

    /**
     * An unknown Case name still answers the default rule (a stale local config must not break a
     * teammate), so the response must not claim the Case that was asked for.
     */
    @Test
    void anUnknownCaseNameFallsBackWithoutClaimingTheRequestedCase() {
        Project project = project("CASEFALL");
        HttpMockRule fallback = create(project, rule("users-default", "/api/users/1", "GET", Map.of(),
                200, "{\"name\":\"Mocked Alice\"}", 10));
        create(project, rule("users-declined", "/api/users/1", "GET", Map.of(CASE_HEADER, "declined"),
                200, "{\"name\":\"Declined\"}", 20));

        ResponseEntity<byte[]> unknown = hit(project, "GET", "/api/users/1", "no-such-case");
        assertThat(unknown.getHeaders().getFirst("X-Mock-Result")).isEqualTo("HIT");
        assertThat(unknown.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(fallback.getId()));
        assertThat(unknown.getHeaders().getFirst(CASE_HEADER)).isNull();
        assertThat(body(unknown)).contains("Mocked Alice");
    }

    /** The marker may also be declared as a structured condition instead of the legacy header map. */
    @Test
    void markerDeclaredAsMatchConditionIsEchoedToo() {
        Project project = project("CASECOND");
        create(project, rule("refund-default", "/refund", "POST", Map.of(), 200, "{\"step\":\"a\"}", 1));
        HttpRuleRequest risk = rule("refund-risk", "/refund", "POST", Map.of(), 200, "{\"step\":\"b\"}", 5);
        create(project, new HttpRuleRequest(risk.name(), risk.path(), risk.method(), risk.matchHeaders(),
                risk.matchQuery(), risk.bodyMatchType(), risk.bodyMatchValue(), risk.statusCode(),
                risk.contentType(), risk.responseBody(), risk.responseHeaders(), risk.delayMs(),
                risk.priority(), risk.enabled(), risk.environmentId(), risk.expiresAt(), risk.permanent(),
                risk.sourceIps(), risk.targetHost(), risk.matchBody(), risk.responseSequence(),
                List.of(headerCondition(CASE_HEADER, "risk-denied"))));

        ResponseEntity<byte[]> denied = hit(project, "POST", "/refund", "risk-denied");
        assertThat(body(denied)).contains("\"step\":\"b\"");
        assertThat(denied.getHeaders().getFirst(CASE_HEADER)).isEqualTo("risk-denied");
    }

    /** A wildcard marker condition tests existence only, so it must not advertise a Case name. */
    @Test
    void wildcardMarkerConditionDoesNotEchoACaseName() {
        Project project = project("CASESTAR");
        create(project, rule("any-case", "/any", "GET", Map.of(CASE_HEADER, "*"), 200, "{\"any\":1}", 5));

        ResponseEntity<byte[]> any = hit(project, "GET", "/any", "whatever");
        assertThat(any.getHeaders().getFirst("X-Mock-Result")).isEqualTo("HIT");
        assertThat(any.getHeaders().getFirst(CASE_HEADER)).isNull();
    }

    /** A Case that came from a business query field stays a plain hit with no Case claim. */
    @Test
    void businessFieldCaseIsNotReportedAsASwitchableCase() {
        Project project = project("CASEQUERY");
        create(project, rule("orders-default", "/api/orders", "GET", Map.of(), null, 200,
                "{\"tier\":\"base\"}", 1));
        create(project, rule("orders-vip", "/api/orders", "GET", Map.of(), Map.of("tier", "vip"), 200,
                "{\"tier\":\"vip\"}", 5));

        ResponseEntity<byte[]> vip = hit(project, "GET", "/api/orders", null, Map.of("tier", "vip"));
        assertThat(body(vip)).contains("\"tier\":\"vip\"");
        assertThat(vip.getHeaders().getFirst(CASE_HEADER)).isNull();
    }

    private MatchCondition headerCondition(String field, String value) {
        try {
            return new MatchCondition("HEADER", field, "equals", objectMapper.readTree("\"" + value + "\""));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private Project project(String prefix) {
        return projectService.create(new ProjectRequest(prefix + System.nanoTime(), prefix + " test", null));
    }

    private HttpMockRule create(Project project, HttpRuleRequest request) {
        return httpRuleService.create(project.getId(), request);
    }

    private HttpRuleRequest rule(String name, String path, String method, Map<String, String> matchHeaders,
                                 int status, String responseBody, int priority) {
        return rule(name, path, method, matchHeaders, null, status, responseBody, priority);
    }

    private HttpRuleRequest rule(String name, String path, String method, Map<String, String> matchHeaders,
                                 Map<String, String> matchQuery, int status, String responseBody,
                                 int priority) {
        return new HttpRuleRequest(name, path, method, matchHeaders, matchQuery,
                "NONE", null, status, "application/json", responseBody,
                null, 0, priority, true, null, null, true, null, null);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path, String selectedCase) {
        return hit(project, method, path, selectedCase, Map.of());
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path, String selectedCase,
                                       Map<String, String> query) {
        MockHttpServletRequest request = new MockHttpServletRequest(method,
                "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        if (selectedCase != null) {
            request.addHeader(CASE_HEADER, selectedCase);
        }
        query.forEach(request::addParameter);
        request.setContentType("application/json");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        return httpMockService.handle(project.getCode(), request);
    }

    private String body(ResponseEntity<byte[]> response) {
        assertThat(response.getBody()).isNotNull();
        return new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
