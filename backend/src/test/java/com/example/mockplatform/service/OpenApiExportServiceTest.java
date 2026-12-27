package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenApiExportServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpRuleService ruleService = mock(HttpRuleService.class);
    private final ProjectService projectService = mock(ProjectService.class);
    private final OpenApiExportService service = new OpenApiExportService(
            ruleService, projectService, new JsonSupport(objectMapper), objectMapper);

    @Test
    void exportsRulesWithRequestExtensionsAndDuplicateAlternates() throws Exception {
        Project project = new Project();
        project.setId(7L);
        project.setCode("demo");
        project.setName("Demo API");
        when(projectService.get(7L)).thenReturn(project);
        when(ruleService.list(7L, "dev")).thenReturn(List.of(
                rule(1L, "GET", "/users/{id}", 200, "{\"id\":\"{{request.pathvar.id}}\"}"),
                rule(2L, "POST", "/orders", 201, "{\"ok\":true}"),
                rule(3L, "POST", "/orders", 202, "{\"queued\":true}"),
                rule(4L, "ANY", "/health", 200, "{\"up\":true}"),
                rule(5L, "GET", "/files/**/meta", 200, "{}")));

        OpenApiExportService.Result result = service.export(7L, "dev");
        JsonNode document = objectMapper.readTree(result.content());

        assertThat(document.path("openapi").asText()).isEqualTo("3.0.3");
        assertThat(document.path("servers").get(0).path("url").asText()).isEqualTo("/mock/demo");
        assertThat(result.fileName()).isEqualTo("demo-dev-openapi.json");

        JsonNode get = document.path("paths").path("/users/{id}").path("get");
        assertThat(get.path("x-mock-rule-id").asLong()).isEqualTo(1);
        assertThat(get.path("responses").path("200").path("content")
                .path("application/json").path("example").path("id").asText())
                .isEqualTo("{{request.pathvar.id}}");

        JsonNode orders = document.path("paths").path("/orders").path("post");
        assertThat(orders.path("x-mock-rule-id").asLong()).isEqualTo(2);
        assertThat(orders.path("x-mock-alternates").get(0).path("x-mock-rule-id").asLong())
                .isEqualTo(3);

        assertThat(document.path("paths").path("/health").path("x-mock-any-method")
                .path("x-mock-any-method").asBoolean()).isTrue();
        assertThat(document.path("paths").has("/files/{wildcard1}/meta")).isTrue();
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("任意方法"));
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("通配路径"));
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("重复"));
    }

    @Test
    void exportsQueryHeaderAndResponseDetails() throws Exception {
        Project project = new Project();
        project.setId(8L);
        project.setCode("api-v2");
        project.setName("API v2");
        when(projectService.get(8L)).thenReturn(project);
        HttpMockRule rule = rule(11L, "GET", "/search", 200, "{\"items\":[]}");
        rule.setMatchQuery("{\"tag\":\"vip\"}");
        rule.setMatchHeaders("{\"X-Tenant\":\"acme\"}");
        rule.setResponseHeaders(Map.of("X-Trace", List.of("trace-1")));
        when(ruleService.list(8L, "test")).thenReturn(List.of(rule));

        JsonNode document = objectMapper.readTree(service.export(8L, "test").content());
        JsonNode operation = document.path("paths").path("/search").path("get");

        assertThat(operation.path("parameters").toString()).contains("tag", "vip", "X-Tenant", "acme");
        assertThat(operation.path("responses").path("200").path("headers")
                .path("X-Trace").path("example").asText()).isEqualTo("trace-1");
    }

    @Test
    void exportsStatefulResponsesAsAnExtensionWithAWarning() throws Exception {
        Project project = new Project();
        project.setId(9L);
        project.setCode("seq");
        project.setName("Sequences");
        when(projectService.get(9L)).thenReturn(project);
        HttpMockRule rule = rule(21L, "POST", "/orders", 202, "{\"state\":\"processing\"}");
        rule.setResponseSequence(new com.example.mockplatform.dto.ResponseSequence("loop", List.of(
                new com.example.mockplatform.dto.ResponseStep(202, null, "{\"state\":\"processing\"}",
                        null, 100),
                new com.example.mockplatform.dto.ResponseStep(200, null, "{\"state\":\"done\"}",
                        null, null))));
        when(ruleService.list(9L, "dev")).thenReturn(List.of(rule));

        OpenApiExportService.Result result = service.export(9L, "dev");
        JsonNode operation = objectMapper.readTree(result.content())
                .path("paths").path("/orders").path("post");

        assertThat(operation.path("x-mock-sequence").path("mode").asText()).isEqualTo("loop");
        assertThat(operation.path("x-mock-sequence").path("steps")).hasSize(2);
        assertThat(operation.path("x-mock-sequence").path("steps").get(0)
                .path("delayMs").asInt()).isEqualTo(100);
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("x-mock-sequence"));
    }

    @Test
    void exportsMatchConditionsAsAnExtensionWithAWarning() throws Exception {
        Project project = new Project();
        project.setId(10L);
        project.setCode("cond");
        project.setName("Conditions");
        when(projectService.get(10L)).thenReturn(project);
        HttpMockRule rule = rule(31L, "POST", "/pay", 200, "{\"ok\":true}");
        rule.setMatchConditions("""
                [{"source":"HEADER","field":"X-Channel","operator":"equals","value":"blue"}]
                """);
        when(ruleService.list(10L, "dev")).thenReturn(List.of(rule));

        OpenApiExportService.Result result = service.export(10L, "dev");
        JsonNode operation = objectMapper.readTree(result.content())
                .path("paths").path("/pay").path("post");

        assertThat(operation.path("x-mock-match-conditions")).hasSize(1);
        assertThat(operation.path("x-mock-match-conditions").get(0).path("source").asText())
                .isEqualTo("HEADER");
        assertThat(operation.path("x-mock-match-conditions").get(0).path("operator").asText())
                .isEqualTo("equals");
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("x-mock-match-conditions"));
    }

    @Test
    void exportsFaultInjectionAsAnExtensionWithAWarning() throws Exception {
        Project project = new Project();
        project.setId(11L);
        project.setCode("fault");
        project.setName("Faults");
        when(projectService.get(11L)).thenReturn(project);
        HttpMockRule rule = rule(41L, "POST", "/pay", 200, "{\"ok\":true}");
        rule.setFaultInjection(new com.example.mockplatform.dto.FaultInjection(
                com.example.mockplatform.dto.FaultInjection.MODE_TIMEOUT, 8000));
        when(ruleService.list(11L, "dev")).thenReturn(List.of(rule));

        OpenApiExportService.Result result = service.export(11L, "dev");
        JsonNode operation = objectMapper.readTree(result.content())
                .path("paths").path("/pay").path("post");

        // 导出必须说清「这条规则会打断连接」，否则文档看起来像正常返回 200。
        assertThat(operation.path("x-mock-fault").path("mode").asText()).isEqualTo("timeout");
        assertThat(operation.path("x-mock-fault").path("holdMs").asInt()).isEqualTo(8000);
        assertThat(result.warnings())
                .anyMatch(warning -> warning.contains("x-mock-fault") && warning.contains("超时中断"));
    }

    @Test
    void normalRulesGetNoFaultExtension() throws Exception {
        Project project = new Project();
        project.setId(12L);
        project.setCode("nofault");
        project.setName("No faults");
        when(projectService.get(12L)).thenReturn(project);
        when(ruleService.list(12L, "dev")).thenReturn(List.of(rule(42L, "POST", "/pay", 200, "{}")));

        OpenApiExportService.Result result = service.export(12L, "dev");
        JsonNode operation = objectMapper.readTree(result.content())
                .path("paths").path("/pay").path("post");

        assertThat(operation.has("x-mock-fault")).isFalse();
        assertThat(result.warnings()).noneMatch(warning -> warning.contains("x-mock-fault"));
    }

    private HttpMockRule rule(Long id, String method, String path, int status, String body) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setName(method + " " + path);
        rule.setMethod(method);
        rule.setPath(path);
        rule.setStatusCode(status);
        rule.setContentType("application/json");
        rule.setResponseBody(body);
        rule.setPriority(0);
        rule.setEnabled(true);
        return rule;
    }
}
