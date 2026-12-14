package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Operator conditions select different rules on the same path by header, query and JSON body.
 * When nothing matches the request stays a 404 and never falls back to a conditionless rule.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:http-match-conditions;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class HttpMatchConditionsIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void samePathRulesHitByHeaderQueryAndBodyConditions() {
        Project project = project("MKOP");
        HttpMockRule blue = httpRuleService.create(project.getId(), rule("blue", 200,
                "{\"rule\":\"blue\"}", List.of(
                        condition("HEADER", "X-Channel", "equals", "\"blue\""))));
        HttpMockRule pay = httpRuleService.create(project.getId(), rule("pay", 200,
                "{\"rule\":\"pay\"}", List.of(
                        condition("QUERY", "scene", "regex", "\"^pay_\\\\d+$\""))));
        HttpMockRule large = httpRuleService.create(project.getId(), rule("large", 200,
                "{\"rule\":\"large\"}", List.of(
                        condition("BODY", "$.order.amount", "equals", "1000"))));

        ResponseEntity<byte[]> headerHit = hit(project, "POST", "/pay",
                Map.of("x-channel", "BLUE"), Map.of(), "{}");
        assertThat(headerHit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(headerHit)).contains("blue");
        assertThat(headerHit.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(blue.getId()));

        ResponseEntity<byte[]> queryHit = hit(project, "POST", "/pay",
                Map.of(), Map.of("scene", "pay_42"), "{}");
        assertThat(queryHit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(queryHit)).contains("pay");
        assertThat(queryHit.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(pay.getId()));

        ResponseEntity<byte[]> bodyHit = hit(project, "POST", "/pay",
                Map.of(), Map.of(), "{\"order\":{\"amount\":\"1000.00\"}}");
        assertThat(bodyHit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(bodyHit)).contains("large");
        assertThat(bodyHit.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(large.getId()));

        ResponseEntity<byte[]> miss = hit(project, "POST", "/pay",
                Map.of(), Map.of("scene", "refund"), "{\"order\":{\"amount\":500}}");
        assertThat(miss.getStatusCode().value()).isEqualTo(404);
        assertThat(body(miss)).contains("CONDITIONS_MISMATCH");
        assertThat(miss.getHeaders().getFirst("X-Mock-Rule-Id")).isNull();
    }

    @Test
    void conditionsCombineWithLegacyHeaderAndQueryMatchersAsAnd() {
        Project project = project("MKLEGACY");
        HttpRuleRequest request = new HttpRuleRequest(
                "combined", "/pay", "POST",
                Map.of("X-Channel", "vip"), Map.of("scene", "pay"),
                "NONE", null, 200, "application/json", "{\"rule\":\"combined\"}",
                null, 0, 0, true, null, null, true, null, null, null, null,
                List.of(condition("HEADER", "X-Tenant", "equals", "\"acme\""),
                        condition("BODY", "$.order.amount", "equals", "1000")));
        HttpMockRule rule = httpRuleService.create(project.getId(), request);

        assertThat(hit(project, "POST", "/pay",
                Map.of("X-Channel", "vip", "X-Tenant", "ACME"), Map.of("scene", "pay"),
                "{\"order\":{\"amount\":1000}}").getStatusCode().value()).isEqualTo(200);
        assertThat(hit(project, "POST", "/pay",
                Map.of("X-Channel", "vip"), Map.of("scene", "pay"),
                "{\"order\":{\"amount\":1000}}").getStatusCode().value()).isEqualTo(404);
        assertThat(hit(project, "POST", "/pay",
                Map.of("X-Channel", "vip", "X-Tenant", "acme"), Map.of("scene", "pay"),
                "{\"order\":{\"amount\":1}}").getStatusCode().value()).isEqualTo(404);

        // Legacy rules without any new condition keep matching exactly as before.
        HttpMockRule legacy = httpRuleService.create(project.getId(), new HttpRuleRequest(
                "legacy", "/legacy", "GET", Map.of("X-Channel", "vip"), null,
                "NONE", null, 200, "application/json", "{\"rule\":\"legacy\"}",
                null, 0, 0, true, null, null, true, null, null));
        ResponseEntity<byte[]> legacyHit = hit(project, "GET", "/legacy",
                Map.of("X-Channel", "vip-internal"), Map.of(), null);
        assertThat(legacyHit.getStatusCode().value()).isEqualTo(200);
        assertThat(legacyHit.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(legacy.getId()));
        assertThat(rule.getId()).isNotNull();
    }

    @Test
    void invalidConditionsAreRejectedOnSave() {
        Project project = project("MKBAD");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), rule("bad regex", 200,
                "{}", List.of(condition("HEADER", "X", "regex", "\"[\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matchConditions")
                .hasMessageContaining("regular expression");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), rule("bad path", 200,
                "{}", List.of(condition("BODY", "order..amount", "equals", "1")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matchConditions");

        assertThatThrownBy(() -> httpRuleService.create(project.getId(), rule("bad source", 200,
                "{}", List.of(condition("COOKIE", "sid", "equals", "\"a\"")))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("matchConditions");
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private MatchCondition condition(String source, String field, String operator, String valueJson) {
        try {
            return new MatchCondition(source, field, operator, objectMapper.readTree(valueJson));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private HttpRuleRequest rule(String name, int status, String responseBody,
                                 List<MatchCondition> conditions) {
        return new HttpRuleRequest(name, "/pay", "POST", null, null,
                "NONE", null, status, "application/json", responseBody,
                null, 0, 0, true, null, null, true, null, null, null, null, conditions);
    }

    private ResponseEntity<byte[]> hit(Project project, String method, String path,
                                       Map<String, String> headers, Map<String, String> query,
                                       String body) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                method, "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        headers.forEach(request::addHeader);
        query.forEach(request::addParameter);
        if (!query.isEmpty()) {
            // Raw query mirrors a real servlet request; addParameter alone leaves it null.
            String rawQuery = query.entrySet().stream()
                    .map(entry -> java.net.URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                            + "=" + java.net.URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                    .collect(java.util.stream.Collectors.joining("&"));
            request.setQueryString(rawQuery);
        }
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
