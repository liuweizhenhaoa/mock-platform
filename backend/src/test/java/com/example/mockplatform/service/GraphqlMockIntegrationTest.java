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
 * GraphQL mock（R41）：新条件源 GRAPHQL_OPERATION 按请求里的 GraphQL 操作名选规则。操作名解析：
 * GET 走查询参数（operationName 优先、query 文本次之）、POST 走体 JSON（operationName 字段优先、
 * query 文本次之）；匿名操作解析为空串；非 GraphQL 请求只有 notExists 能匹配。失败与其它条件
 * 一样进入 404 诊断（CONDITIONS_MISMATCH），不回落无条件规则。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:graphql-mock;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class GraphqlMockIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void postBodyOperationNameAndQueryTextBothSelectRules() {
        Project project = project("GQLPOST");
        HttpMockRule create = httpRuleService.create(project.getId(), rule("create", "POST", "/graphql",
                "{\"op\":\"CreateOrder\"}", List.of(gql("equals", "\"CreateOrder\""))));
        HttpMockRule query = httpRuleService.create(project.getId(), rule("query", "POST", "/graphql",
                "{\"op\":\"Orders\"}", List.of(gql("equals", "\"Orders\""))));

        // POST 体 operationName 字段优先
        ResponseEntity<byte[]> hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"operationName\":\"CreateOrder\",\"query\":\"query Orders { orders { id } }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(body(hit)).contains("CreateOrder");
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(create.getId()));

        // operationName 缺省时解析 query 文本里的命名操作
        hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"mutation CreateOrder($input: OrderInput) { create(input: $input) { id } }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(create.getId()));

        hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"query Orders { orders { id } }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(query.getId()));
    }

    @Test
    void anonymousOperationMatchesEmptyNameAndExistsAlwaysHits() {
        Project project = project("GQLANON");
        HttpMockRule anon = httpRuleService.create(project.getId(), rule("anon", "POST", "/graphql",
                "{\"op\":\"anonymous\"}", List.of(gql("equals", "\"\""))));
        HttpMockRule any = httpRuleService.create(project.getId(), rule("any", "POST", "/graphql",
                "{\"op\":\"any\"}", List.of(gql("exists", "null"))));

        ResponseEntity<byte[]> hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"{ orders { id } }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(anon.getId()));

        // exists：是 GraphQL 请求即满足（含匿名）
        hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"query Ping { ping }\"}");
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(any.getId()));
    }

    @Test
    void getRequestsResolveOperationFromQueryParams() {
        Project project = project("GQLGET");
        HttpMockRule rule = httpRuleService.create(project.getId(), rule("getop", "GET", "/graphql",
                "{\"op\":\"from-query\"}", List.of(gql("equals", "\"Orders\""))));

        // GET ?operationName= 优先
        ResponseEntity<byte[]> hit = hit(project, "GET", "/graphql", Map.of(), Map.of(),
                null);
        assertThat(hit.getStatusCode().value()).isEqualTo(404);
        assertThat(hit.getHeaders().getFirst("X-Mock-Miss-Reason")).isEqualTo("CONDITIONS_MISMATCH");

        hit = hit(project, "GET", "/graphql", Map.of(), Map.of("operationName", "Orders"), null);
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(rule.getId()));

        // GET 只有 query 文本参数也能解析命名操作
        hit = hit(project, "GET", "/graphql", Map.of(), Map.of("query", "query Orders { orders }"), null);
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(rule.getId()));

        // GET query 参数是匿名操作：equals "" 命中
        HttpMockRule anon = httpRuleService.create(project.getId(), rule("getanon", "GET", "/graphql",
                "{\"op\":\"anon\"}", List.of(gql("equals", "\"\""))));
        hit = hit(project, "GET", "/graphql", Map.of(), Map.of("query", "{ ping }"), null);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(anon.getId()));
    }

    @Test
    void notEqualsContainsRegexAndNonGraphqlRejection() {
        Project project = project("GQLOPS");
        httpRuleService.create(project.getId(), rule("ne", "POST", "/graphql",
                "{\"op\":\"ne\"}", List.of(gql("notEquals", "\"Orders\""))));
        httpRuleService.create(project.getId(), rule("ct", "POST", "/graphql",
                "{\"op\":\"ct\"}", List.of(gql("contains", "\"Order\""))));
        httpRuleService.create(project.getId(), rule("rx", "POST", "/graphql",
                "{\"op\":\"rx\"}", List.of(gql("regex", "\"^Create.*\""))));
        httpRuleService.create(project.getId(), rule("neg", "POST", "/graphql",
                "{\"op\":\"neg\"}", List.of(gql("notExists", "null"))));

        // 命中 notEquals（操作名不是 Orders）且包含 Order
        ResponseEntity<byte[]> hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"mutation CreateOrder { create }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(latestRule(project, "ne").getId()));

        // 非 GraphQL 请求：只有 notExists 匹配
        hit = hit(project, "POST", "/graphql", Map.of(), Map.of(), "{\"amount\":1}");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(latestRule(project, "neg").getId()));

        // 非 JSON 请求体也判为非 GraphQL
        hit = hit(project, "POST", "/graphql", Map.of(), Map.of(), "plain text");
        assertThat(hit.getStatusCode().value()).isEqualTo(200);
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isEqualTo(String.valueOf(latestRule(project, "neg").getId()));
    }

    @Test
    void mismatchFailsWithDiagnosticMessageAndNeverFallsBack() {
        Project project = project("GQLMISS");
        httpRuleService.create(project.getId(), rule("only", "POST", "/graphql",
                "{\"op\":\"only\"}", List.of(gql("equals", "\"Orders\""))));

        ResponseEntity<byte[]> hit = hit(project, "POST", "/graphql", Map.of(), Map.of(),
                "{\"query\":\"mutation CancelOrder { cancel }\"}");
        assertThat(hit.getStatusCode().value()).isEqualTo(404);
        assertThat(body(hit)).contains("CONDITIONS_MISMATCH");
        assertThat(body(hit)).contains("CancelOrder").contains("GraphQL 操作名");
        assertThat(hit.getHeaders().getFirst("X-Mock-Rule-Id")).isNull();
    }

    @Test
    void normalizeRejectsUnknownSourceButAcceptsGraphqlWithoutField() {
        assertThatThrownBy(() -> MatchConditionMatcher.normalize(List.of(
                new MatchCondition("GQL", null, "equals", text("\"x\"")))))
                .isInstanceOf(IllegalArgumentException.class);
        List<MatchCondition> normalized = MatchConditionMatcher.normalize(List.of(
                new MatchCondition("graphql_operation", "ignored", "equals", text("\"Orders\""))));
        assertThat(normalized.get(0).source()).isEqualTo("GRAPHQL_OPERATION");
        assertThat(normalized.get(0).field()).isNull();
        assertThat(MatchConditionMatcher.needsBody(normalized)).isFalse();
        assertThat(MatchConditionMatcher.needsGraphql(normalized)).isTrue();
    }

    // ------------------------------------------------------------------ helpers

    private HttpMockRule latestRule(Project project, String name) {
        return project == null ? null : httpRuleService.list(project.getId(), "default").stream()
                .filter(r -> name.equals(r.getName()))
                .findFirst()
                .orElseThrow();
    }

    private MatchCondition gql(String operator, String valueJson) {
        return condition("GRAPHQL_OPERATION", null, operator, valueJson);
    }

    private MatchCondition condition(String source, String field, String operator, String valueJson) {
        try {
            return new MatchCondition(source, field, operator, objectMapper.readTree(valueJson));
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private com.fasterxml.jackson.databind.JsonNode text(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest rule(String name, String method, String path, String responseBody,
                                 List<MatchCondition> conditions) {
        return new HttpRuleRequest(name, path, method, null, null,
                "NONE", null, 200, "application/json", responseBody,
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
        return response.getBody() == null ? "" : new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
