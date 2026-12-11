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
    void missingEnvHeaderSignalsDefaultAndNoDefaultEnvironmentReturns400() {
        Project project = project("MKENV");
        httpRuleService.create(project.getId(), request("base pay", "/pay", "POST",
                null, null, "NONE", null, 200, "{\"success\":true}", null, 0));

        ResponseEntity<byte[]> defaulted = hit(project, "POST", "/pay", Map.of(), null);
        assertThat(defaulted.getStatusCode().value()).isEqualTo(200);
        assertThat(defaulted.getHeaders().getFirst(HttpMockService.ENV_SOURCE_HEADER)).isEqualTo("default");

        ResponseEntity<byte[]> explicit = hit(project, "POST", "/pay",
                Map.of("X-Mock-Env", "default"), null);
        assertThat(explicit.getStatusCode().value()).isEqualTo(200);
        assertThat(explicit.getHeaders().getFirst(HttpMockService.ENV_SOURCE_HEADER)).isNull();

        ResponseEntity<byte[]> noRule = hit(project, "POST", "/unknown", Map.of(), null);
        assertThat(noRule.getStatusCode().value()).isEqualTo(404);
        assertThat(noRule.getHeaders().getFirst(HttpMockService.ENV_SOURCE_HEADER)).isEqualTo("default");
        assertThat(body(noRule)).contains("X-Mock-Env");

        Environment environment = projectService.listEnvironments(project.getId()).get(0);
        environment.setDefault(false);
        environmentRepository.save(environment);
        try {
            ResponseEntity<byte[]> rejected = hit(project, "POST", "/pay", Map.of(), null);
            assertThat(rejected.getStatusCode().value()).isEqualTo(400);
            assertThat(body(rejected)).contains("NO_DEFAULT_ENVIRONMENT");
        } finally {
            environment.setDefault(true);
            environmentRepository.save(environment);
        }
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
        headers.forEach(request::addHeader);
        if (body != null) {
            request.setContentType("application/json");
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        return httpMockService.handle(project.getCode(), request);
    }

    private String body(ResponseEntity<byte[]> response) {
        assertThat(response.getBody()).isNotNull();
        return new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
