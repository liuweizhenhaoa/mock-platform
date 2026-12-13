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

class PostmanExportServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpRuleService ruleService = mock(HttpRuleService.class);
    private final ProjectService projectService = mock(ProjectService.class);
    private final PostmanExportService service = new PostmanExportService(
            ruleService, projectService, new JsonSupport(objectMapper), objectMapper);

    @Test
    void exportsCollectionWithUrlHeadersAndSavedResponse() throws Exception {
        Project project = new Project();
        project.setId(3L);
        project.setCode("demo");
        project.setName("Demo");
        when(projectService.get(3L)).thenReturn(project);

        HttpMockRule rule = new HttpMockRule();
        rule.setId(5L);
        rule.setName("Get user");
        rule.setMethod("GET");
        rule.setPath("/users/{id}");
        rule.setMatchQuery("{\"tag\":\"vip\"}");
        rule.setMatchHeaders("{\"X-Tenant\":\"acme\"}");
        rule.setStatusCode(200);
        rule.setContentType("application/json");
        rule.setResponseBody("{\"id\":1}");
        rule.setResponseHeaders(Map.of("X-Trace", List.of("trace-1")));
        rule.setEnabled(true);
        when(ruleService.list(3L, "dev")).thenReturn(List.of(rule));

        PostmanExportService.Result result = service.export(3L, "dev");
        JsonNode collection = objectMapper.readTree(result.content());

        assertThat(collection.path("info").path("schema").asText())
                .isEqualTo("https://schema.getpostman.com/json/collection/v2.1.0/collection.json");
        assertThat(collection.path("variable").get(0).path("value").asText())
                .isEqualTo("http://localhost:8081/mock/demo");
        JsonNode item = collection.path("item").get(0);
        assertThat(item.path("request").path("url").path("raw").asText())
                .isEqualTo("{{baseUrl}}/users/:id?tag=vip");
        assertThat(item.path("request").path("header").toString())
                .contains("X-Mock-Env", "dev", "X-Tenant", "acme");
        assertThat(item.path("response").get(0).path("code").asInt()).isEqualTo(200);
        assertThat(item.path("response").get(0).path("body").asText()).isEqualTo("{\"id\":1}");
        assertThat(item.path("response").get(0).path("header").toString())
                .contains("Content-Type", "X-Trace", "trace-1");
    }

    @Test
    void warnsWhenWildcardSegmentsBecomePathParameters() {
        Project project = new Project();
        project.setId(4L);
        project.setCode("demo");
        project.setName("Demo");
        when(projectService.get(4L)).thenReturn(project);
        HttpMockRule rule = new HttpMockRule();
        rule.setId(6L);
        rule.setName("Files");
        rule.setMethod("GET");
        rule.setPath("/files/**/meta");
        rule.setStatusCode(200);
        rule.setResponseBody("{}");
        rule.setEnabled(true);
        when(ruleService.list(4L, "dev")).thenReturn(List.of(rule));

        PostmanExportService.Result result = service.export(4L, "dev");

        assertThat(result.warnings()).anyMatch(warning -> warning.contains("路径参数"));
    }
}
