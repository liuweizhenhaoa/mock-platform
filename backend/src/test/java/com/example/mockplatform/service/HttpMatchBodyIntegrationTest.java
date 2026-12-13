package com.example.mockplatform.service;

import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * matchBody selects different rules for different request payloads (amount / batch), combines
 * with header and query conditions as AND, and explains misses in diagnostics. Legacy rules
 * without matchBody keep the previous behaviour.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:http-match-body;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpMatchBodyIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void differentAmountsHitDifferentRulesAndUnmatchedAmountsDoNotFallBack() {
        Project project = project("MKAMT");
        HttpMockRule small = httpRuleService.create(project.getId(), payRule(project.getId(),
                "small amount", 200, "{\"tier\":\"small\"}",
                List.of(condition("amount", "equals", "100"))));
        HttpMockRule large = httpRuleService.create(project.getId(), payRule(project.getId(),
                "large amount", 200, "{\"tier\":\"large\"}",
                List.of(condition("amount", "gte", "1000"))));

        ResponseEntity<byte[]> smallHit = hit(project, "POST", "/pay", "{\"amount\":100}");
        assertThat(smallHit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(smallHit)).contains("small");
        assertThat(smallHit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(small.getId()));
        assertThat(smallHit.getHeaders().getFirst(HttpMockService.MATCH_MODE_HEADER)).isEqualTo("exact");

        ResponseEntity<byte[]> largeHit = hit(project, "POST", "/pay", "{\"amount\":\"1000.00\"}");
        assertThat(largeHit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(largeHit)).contains("large");
        assertThat(largeHit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(large.getId()));

        // The legacy body-only fallback must not answer with a rule whose matchBody failed.
        ResponseEntity<byte[]> miss = hit(project, "POST", "/pay", "{\"amount\":500}");
        assertThat(miss.getStatusCode().value()).isEqualTo(404);
        assertThat(body(miss)).contains("BODY_MISMATCH");
        assertThat(miss.getHeaders().getFirst(HttpMockService.MATCH_MODE_HEADER)).isNull();
    }

    @Test
    void matchBodyCombinesWithHeadersQueryAndNestedFieldsAsAnd() throws Exception {
        Project project = project("MKAND");
        List<BodyCondition> conditions = List.of(
                condition("order.amount", "gte", "100"),
                condition("order.batchNo", "regex", "\"B-\\\\d{4}\""));
        HttpMockRule rule = httpRuleService.create(project.getId(), new HttpRuleRequest(
                "vip pay", "/pay", "POST",
                Map.of("X-Channel", "vip"), Map.of("scene", "pay"),
                "NONE", null, 200, "application/json", "{\"ok\":true}",
                null, 0, 0, true, null, null, true, null, null, conditions));

        ResponseEntity<byte[]> headersMiss = hit(project, "POST", "/pay",
                Map.of(), Map.of("scene", "pay"),
                "{\"order\":{\"amount\":100,\"batchNo\":\"B-2026\"}}");
        assertThat(headersMiss.getStatusCode().value()).isEqualTo(404);
        assertThat(body(headersMiss)).contains("HEADERS_MISMATCH");

        ResponseEntity<byte[]> queryMiss = hit(project, "POST", "/pay",
                Map.of("X-Channel", "vip"), Map.of(),
                "{\"order\":{\"amount\":100,\"batchNo\":\"B-2026\"}}");
        assertThat(queryMiss.getStatusCode().value()).isEqualTo(404);
        assertThat(body(queryMiss)).contains("QUERY_MISMATCH");

        ResponseEntity<byte[]> hit = hit(project, "POST", "/pay",
                Map.of("X-Channel", "vip"), Map.of("scene", "pay"),
                "{\"order\":{\"amount\":\"100.00\",\"batchNo\":\"B-2026\"},\"extra\":1}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(rule.getId()));
    }

    @Test
    void diagnosticsExplainWhichFieldConditionFailed() throws Exception {
        Project project = project("MKDIAG");
        httpRuleService.create(project.getId(), payRule(project.getId(), "amount rule", 200,
                "{\"ok\":true}", List.of(condition("amount", "gte", "1000"))));

        ResponseEntity<byte[]> miss = hit(project, "POST", "/pay", "{\"amount\":500}");
        assertThat(miss.getStatusCode().value()).isEqualTo(404);

        InvocationLog log = logService.query(project.getId(), "HTTP", false, null, null, 0, 10)
                .getContent().get(0);
        JsonNode diagnostics = objectMapper.readTree(log.getDiagnostics());
        JsonNode condition = diagnostics.at("/candidates/0/failedConditions/0");
        assertThat(condition.path("type").asText()).isEqualTo("BODY_CONDITION");
        assertThat(condition.path("path").asText()).isEqualTo("amount");
        assertThat(condition.path("operator").asText()).isEqualTo("gte");
        assertThat(condition.path("actual").asText()).isEqualTo("500");
        assertThat(condition.path("message").asText()).contains("不满足");
    }

    @Test
    void invalidBodiesAndInvalidRulesAreReported() {
        Project project = project("MKINV");
        httpRuleService.create(project.getId(), payRule(project.getId(), "amount rule", 200,
                "{\"ok\":true}", List.of(condition("amount", "gte", "1000"))));

        ResponseEntity<byte[]> notJson = hit(project, "POST", "/pay", "amount=1000");
        assertThat(notJson.getStatusCode().value()).isEqualTo(404);
        assertThat(body(notJson)).contains("BODY_INVALID");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), payRule(project.getId(),
                "bad operator", 200, "{}", List.of(condition("amount", "between", "1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matchBody");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), payRule(project.getId(),
                "bad path", 200, "{}", List.of(condition("order..amount", "equals", "1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty segment");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), payRule(project.getId(),
                "bad regex", 200, "{}", List.of(condition("batchNo", "regex", "\"[\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("regular expression");
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private BodyCondition condition(String path, String operator, String valueJson) {
        try {
            return new BodyCondition(path, operator, objectMapper.readTree(valueJson));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private HttpRuleRequest payRule(Long projectId, String name, int status, String responseBody,
                                    List<BodyCondition> matchBody) {
        return new HttpRuleRequest(name, "/pay", "POST", null, null,
                "NONE", null, status, "application/json", responseBody,
                null, 0, 0, true, null, null, true, null, null, matchBody);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path, String body) {
        return hit(project, method, path, Map.of(), body);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path,
                                       Map<String, String> headers, String body) {
        return hit(project, method, path, headers, Map.of(), body);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path,
                                       Map<String, String> headers, Map<String, String> query,
                                       String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                method, "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        headers.forEach(request::addHeader);
        query.forEach(request::addParameter);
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
