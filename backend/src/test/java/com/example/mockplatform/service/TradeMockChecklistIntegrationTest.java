package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Covers the TradeAgent checklist items on the Mock side:
 * response templates, JSON body wildcard + fallback, scenario routing, default-env signalling,
 * and the X-Trace-Id / X-Trade-Batch log filters.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:trade-checklist;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class TradeMockChecklistIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private EnvironmentRepository environmentRepository;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void responseBodySupportsUuidIntNowAndSeqTokens() throws Exception {
        Project project = project("MKTPL");
        httpRuleService.create(project.getId(), request("template", "/tpl", "GET",
                null, null, "NONE", null, 200,
                "{\"id\":\"{{random.uuid}}\",\"n\":{{random.int:7:7}},\"t\":\"{{now}}\",\"s\":{{seq}}}",
                null, 0));

        String first = body(hit(project, "GET", "/tpl", Map.of(), null));
        String second = body(hit(project, "GET", "/tpl", Map.of(), null));

        var firstJson = objectMapper.readTree(first);
        UUID.fromString(firstJson.get("id").asText());
        assertThat(firstJson.get("n").asInt()).isEqualTo(7);
        Instant.parse(firstJson.get("t").asText());
        long firstSeq = firstJson.get("s").asLong();
        long secondSeq = objectMapper.readTree(second).get("s").asLong();
        assertThat(secondSeq).isEqualTo(firstSeq + 1);
        assertThat(first).doesNotContain("{{");
    }

    @Test
    void jsonWildcardMatchesPreferredAndMissingBodyFieldFallsBack() {
        Project project = project("MKBODY");
        httpRuleService.create(project.getId(), request("pay", "/pay", "POST",
                null, null, "JSON", "{\"orderNo\":\"*\"}", 200,
                "{\"success\":true}", null, 0));

        ResponseEntity<byte[]> exact = hit(project, "POST", "/pay", Map.of(),
                "{\"orderNo\":\"ORD-1\",\"amount\":10}");
        assertThat(exact.getStatusCode().value()).isEqualTo(200);
        assertThat(exact.getHeaders().getFirst(HttpMockService.MATCH_MODE_HEADER)).isEqualTo("exact");
        assertThat(body(exact)).isEqualTo("{\"success\":true}");

        ResponseEntity<byte[]> noBody = hit(project, "POST", "/pay", Map.of(), null);
        assertThat(noBody.getStatusCode().value()).isEqualTo(200);
        assertThat(noBody.getHeaders().getFirst(HttpMockService.MATCH_MODE_HEADER)).isEqualTo("fallback");

        ResponseEntity<byte[]> otherField = hit(project, "POST", "/pay", Map.of(), "{\"amount\":10}");
        assertThat(otherField.getStatusCode().value()).isEqualTo(200);
        assertThat(otherField.getHeaders().getFirst(HttpMockService.MATCH_MODE_HEADER)).isEqualTo("fallback");
    }

    @Test
    void scenarioHeaderSelectsScenarioRuleAndAbsenceKeepsBaseRule() {
        Project project = project("MKSCEN");
        httpRuleService.create(project.getId(), request("base pay", "/pay", "POST",
                null, null, "NONE", null, 200, "{\"success\":true}", null, 0));
        httpRuleService.create(project.getId(), request("pay 5xx", "/pay", "POST",
                Map.of("X-Mock-Scenario", "pay-5xx"), null, "NONE", null, 503,
                "{\"code\":\"GATEWAY_5XX\"}", null, 100));

        ResponseEntity<byte[]> normal = hit(project, "POST", "/pay", Map.of(), null);
        assertThat(normal.getStatusCode().value()).isEqualTo(200);
        assertThat(body(normal)).contains("success");

        ResponseEntity<byte[]> scenario = hit(project, "POST", "/pay",
                Map.of("X-Mock-Scenario", "pay-5xx"), null);
        assertThat(scenario.getStatusCode().value()).isEqualTo(503);
        assertThat(body(scenario)).contains("GATEWAY_5XX");

        ResponseEntity<byte[]> unknownScenario = hit(project, "POST", "/pay",
                Map.of("X-Mock-Scenario", "not-a-scenario"), null);
        assertThat(unknownScenario.getStatusCode().value()).isEqualTo(200);
        assertThat(body(unknownScenario)).contains("success");
    }

    @Test
    void missingEnvHeaderIsA400DistinctFromNoRule() {
        Project project = project("MKENV");
        httpRuleService.create(project.getId(), request("base pay", "/pay", "POST",
                null, null, "NONE", null, 200, "{\"success\":true}", null, 0));

        ResponseEntity<byte[]> missing = hitWithoutEnv(project, "POST", "/pay");
        assertThat(missing.getStatusCode().value()).isEqualTo(400);
        assertThat(body(missing)).contains("MISSING_ENV", "X-Mock-Env", "default");
        assertThat(missing.getHeaders().getFirst("X-Mock-Result")).isEqualTo("MISS");

        ResponseEntity<byte[]> explicit = hit(project, "POST", "/pay",
                Map.of("X-Mock-Env", "default"), null);
        assertThat(explicit.getStatusCode().value()).isEqualTo(200);

        ResponseEntity<byte[]> noRule = hit(project, "POST", "/unknown",
                Map.of("X-Mock-Env", "default"), null);
        assertThat(noRule.getStatusCode().value()).isEqualTo(404);
        assertThat(body(noRule)).contains("NO_RULE");
        assertThat(body(noRule)).doesNotContain("MISSING_ENV");

        ResponseEntity<byte[]> unknownEnv = hit(project, "POST", "/pay",
                Map.of("X-Mock-Env", "nope"), null);
        assertThat(unknownEnv.getStatusCode().value()).isEqualTo(404);
        assertThat(body(unknownEnv)).contains("ENV_NOT_FOUND");
    }

    @Test
    void lowerPriorityRuleThatAlsoMatchesIsReportedAsShadowed() throws Exception {
        Project project = project("MKSHADOW");
        HttpMockRule scenario = httpRuleService.create(project.getId(), request("scenario",
                "/pay", "POST", Map.of("X-Mock-Scenario", "pay-timeout"), null,
                "NONE", null, 200, "{\"scenario\":true}", null, 100));
        HttpMockRule base = httpRuleService.create(project.getId(), request("base",
                "/pay", "POST", null, null, "NONE", null, 200,
                "{\"scenario\":false}", null, 0));

        ResponseEntity<byte[]> response = hit(project, "POST", "/pay",
                Map.of("X-Mock-Scenario", "pay-timeout"), null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(scenario.getId()));

        InvocationLog log = logService.query(project.getId(), "HTTP", null, null, null, 0, 20)
                .getContent().stream().findFirst().orElseThrow();
        var diagnostics = objectMapper.readTree(log.getDiagnostics());
        var baseCandidate = java.util.stream.StreamSupport
                .stream(diagnostics.get("candidates").spliterator(), false)
                .filter(candidate -> candidate.get("ruleId").asLong() == base.getId())
                .findFirst().orElseThrow();
        assertThat(baseCandidate.get("matched").asBoolean()).isFalse();
        assertThat(baseCandidate.get("failedConditions")).isEmpty();
        assertThat(baseCandidate.get("shadowedBy").asLong()).isEqualTo(scenario.getId());
        assertThat(baseCandidate.get("shadowedByName").asText()).isEqualTo("scenario");
    }

    @Test
    void traceAndTradeBatchHeadersAreStoredAndFilterable() throws Exception {
        Project project = project("MKLOG");
        httpRuleService.create(project.getId(), request("pay", "/pay", "POST",
                null, null, "NONE", null, 200, "{\"success\":true}", null, 0));

        ResponseEntity<byte[]> response = hit(project, "POST", "/pay",
                Map.of("X-Trace-Id", "client-trace-9", "X-Trade-Batch", "BATCH-9"), null);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        String platformTrace = response.getHeaders().getFirst("X-Mock-Trace-Id");
        assertThat(platformTrace).isNotBlank();

        InvocationLog log = logService.query(project.getId(), "HTTP", null, null,
                "client-trace-9", 0, 20).getContent().stream().findFirst().orElseThrow();
        assertThat(log.getClientTraceId()).isEqualTo("client-trace-9");
        assertThat(log.getTradeBatch()).isEqualTo("BATCH-9");
        assertThat(log.getTraceId()).isEqualTo(platformTrace);

        var byBatch = logService.query(project.getId(), "HTTP", null, null, null, null,
                null, null, "BATCH-9", 0, 20);
        assertThat(byBatch.getTotalElements()).isEqualTo(1);

        mockMvc.perform(get("/api/projects/{id}/logs", project.getId())
                        .param("tradeBatch", "BATCH-9")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].clientTraceId").value("client-trace-9"))
                .andExpect(jsonPath("$.content[0].tradeBatch").value("BATCH-9"));

        mockMvc.perform(get("/api/projects/{id}/logs", project.getId())
                        .param("traceId", "client-trace-9")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        // Generic request-header filtering replaces the hard-coded business batch filter.
        var byHeader = logService.query(project.getId(), "HTTP", null, null, null, null,
                null, null, null, "X-Trade-Batch", "BATCH-9", 0, 20);
        assertThat(byHeader.getTotalElements()).isEqualTo(1);
        var byHeaderNameOnly = logService.query(project.getId(), "HTTP", null, null, null, null,
                null, null, null, "x-trace-id", null, 0, 20);
        assertThat(byHeaderNameOnly.getTotalElements()).isEqualTo(1);
        var byHeaderValueOnly = logService.query(project.getId(), "HTTP", null, null, null, null,
                null, null, null, null, "client-trace-9", 0, 20);
        assertThat(byHeaderValueOnly.getTotalElements()).isEqualTo(1);
        var byHeaderMiss = logService.query(project.getId(), "HTTP", null, null, null, null,
                null, null, null, "X-Trade-Batch", "BATCH-404", 0, 20);
        assertThat(byHeaderMiss.getTotalElements()).isZero();

        mockMvc.perform(get("/api/projects/{id}/logs", project.getId())
                        .param("headerName", "X-Trade-Batch")
                        .param("headerValue", "BATCH-9")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].tradeBatch").value("BATCH-9"));
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }

    private HttpRuleRequest request(String name, String path, String method,
                                    Map<String, String> matchHeaders, Map<String, String> matchQuery,
                                    String bodyMatchType, String bodyMatchValue,
                                    int statusCode, String responseBody,
                                    Map<String, java.util.List<String>> responseHeaders,
                                    int priority) {
        return new HttpRuleRequest(name, path, method, matchHeaders, matchQuery,
                bodyMatchType, bodyMatchValue, statusCode, "application/json", responseBody,
                responseHeaders, 0, priority, true, null, null, true, null, null);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path,
                                       Map<String, String> headers, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                method, "/mock/" + project.getCode() + path);
        // X-Mock-Env is mandatory; the default-env fallback was removed so a missing header
        // cannot silently route to whichever environment happens to be default.
        if (!headers.containsKey("X-Mock-Env")) {
            request.addHeader("X-Mock-Env", "default");
        }
        headers.forEach(request::addHeader);
        if (body != null) {
            request.setContentType("application/json");
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        return httpMockService.handle(project.getCode(), request);
    }

    private ResponseEntity<byte[]> hitWithoutEnv(Project project, String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                method, "/mock/" + project.getCode() + path);
        return httpMockService.handle(project.getCode(), request);
    }

    private String body(ResponseEntity<byte[]> response) {
        assertThat(response.getBody()).isNotNull();
        return new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
