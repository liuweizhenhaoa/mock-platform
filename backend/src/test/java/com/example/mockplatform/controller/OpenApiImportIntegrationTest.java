package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end preview/execute behaviour in local no-login mode: conflict classification,
 * skip/overwrite, specHash guard, production rejection and real {@code /mock} hits.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:openapi-import;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class OpenApiImportIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @Test
    void previewExecuteAndMockHitForOpenApi3() throws Exception {
        Project project = project("OA3");
        Environment dev = environment(project, "dev", false);
        String doc = """
                {
                  "openapi": "3.0.3",
                  "servers": [{"url": "/api"}],
                  "paths": {
                    "/orders/{id}": {
                      "get": {
                        "responses": {"200": {"content": {"application/json": {
                          "example": {"orderId": 42, "status": "PAID"}}}}}
                      }
                    },
                    "/ping": {
                      "get": {
                        "responses": {"200": {"content": {"application/json": {
                          "example": {"pong": true}}}}}
                      }
                    }
                  }
                }
                """;

        JsonNode preview = preview(project.getId(), dev.getId(), doc);
        assertThat(preview.get("counts").get("new").asInt()).isEqualTo(2);
        assertThat(preview.get("specHash").asText()).hasSize(64);
        assertThat(preview.get("rows")).hasSize(2);
        JsonNode pingRow = row(preview, "GET /api/ping");
        assertThat(pingRow.get("status").asText()).isEqualTo("new");
        assertThat(pingRow.get("rule").get("path").asText()).isEqualTo("/api/ping");
        assertThat(pingRow.get("rule").get("environmentId").asLong()).isEqualTo(dev.getId());
        assertThat(pingRow.get("rule").has("expiresAt")).isFalse();

        JsonNode result = execute(project.getId(), dev.getId(), doc,
                preview.get("specHash").asText(), "skip",
                List.of("GET /api/orders/{id}", "GET /api/ping"));
        assertThat(result.get("created").asInt()).isEqualTo(2);
        assertThat(result.get("updated").asInt()).isZero();
        assertThat(result.get("errors")).isEmpty();

        List<HttpMockRule> rules = httpRuleService.list(project.getId(), "dev");
        assertThat(rules).hasSize(2);
        assertThat(rules).allSatisfy(rule -> {
            assertThat(rule.isEnabled()).isTrue();
            assertThat(rule.getTargetHost()).isNull();
            assertThat(rule.getExpiresAt()).isNull();
        });

        mockMvc.perform(get("/mock/" + project.getCode() + "/api/ping")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-Mock-Result", "HIT"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"pong\":true}"));
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/orders/99")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"orderId\":42,\"status\":\"PAID\"}"));

        JsonNode secondPreview = preview(project.getId(), dev.getId(), doc);
        assertThat(secondPreview.get("counts").get("unchanged").asInt()).isEqualTo(2);
        assertThat(secondPreview.get("counts").get("conflict").asInt()).isZero();
    }

    @Test
    void skipAndOverwriteHandleAChangedDocument() throws Exception {
        Project project = project("OAOVER");
        Environment dev = environment(project, "dev", false);
        String first = docWithPingBody("{\"pong\":true}");
        JsonNode preview = preview(project.getId(), dev.getId(), first);
        execute(project.getId(), dev.getId(), first, preview.get("specHash").asText(), "skip",
                List.of("GET /ping"));

        String changed = docWithPingBody("{\"pong\":false}");
        JsonNode conflictPreview = preview(project.getId(), dev.getId(), changed);
        JsonNode row = row(conflictPreview, "GET /ping");
        assertThat(row.get("status").asText()).isEqualTo("conflict");
        assertThat(row.get("reason").asText()).contains("相同身份规则");

        JsonNode skipped = execute(project.getId(), dev.getId(), changed,
                conflictPreview.get("specHash").asText(), "skip", List.of("GET /ping"));
        assertThat(skipped.get("skipped").asInt()).isEqualTo(1);
        assertThat(skipped.get("updated").asInt()).isZero();
        assertThat(rules(project, dev)).hasSize(1);
        assertThat(rules(project, dev).get(0).getResponseBody()).isEqualTo("{\"pong\":true}");

        JsonNode overwritten = execute(project.getId(), dev.getId(), changed,
                conflictPreview.get("specHash").asText(), "overwrite", List.of("GET /ping"));
        assertThat(overwritten.get("updated").asInt()).isEqualTo(1);
        assertThat(rules(project, dev)).hasSize(1);
        assertThat(rules(project, dev).get(0).getResponseBody()).isEqualTo("{\"pong\":false}");
    }

    @Test
    void crossUserConflictIsExposedAndOverwriteUpdatesTheExistingRule() throws Exception {
        Project project = project("OACROSS");
        Environment dev = environment(project, "dev", false);
        HttpMockRule foreign = httpRuleService.create(project.getId(),
                new com.example.mockplatform.dto.HttpRuleRequest(
                        "alice rule", "/shared", "GET", null, null, "NONE", null,
                        200, "application/json", "{\"owner\":\"alice\"}", null, 0, 0,
                        true, dev.getId(), null, true, null, null, null));
        foreign.setCreatedBy("alice");
        ruleRepository.saveAndFlush(foreign);

        String doc = docWithPath("/shared", "{\"owner\":\"import\"}");
        JsonNode preview = preview(project.getId(), dev.getId(), doc);
        JsonNode row = row(preview, "GET /shared");
        assertThat(row.get("status").asText()).isEqualTo("conflict");
        assertThat(row.get("reason").asText()).contains("他人").contains("alice");

        JsonNode skipped = execute(project.getId(), dev.getId(), doc,
                preview.get("specHash").asText(), "skip", List.of("GET /shared"));
        assertThat(skipped.get("skipped").asInt()).isEqualTo(1);
        assertThat(ruleRepository.findById(foreign.getId()).orElseThrow().getResponseBody())
                .isEqualTo("{\"owner\":\"alice\"}");

        JsonNode overwritten = execute(project.getId(), dev.getId(), doc,
                preview.get("specHash").asText(), "overwrite", List.of("GET /shared"));
        assertThat(overwritten.get("updated").asInt()).isEqualTo(1);
        assertThat(ruleRepository.findById(foreign.getId()).orElseThrow().getResponseBody())
                .isEqualTo("{\"owner\":\"import\"}");
    }

    @Test
    void specHashMismatchAndEmptySelectionAreRejected() throws Exception {
        Project project = project("OAHASH");
        Environment dev = environment(project, "dev", false);
        String doc = docWithPath("/x", "{\"ok\":true}");
        JsonNode preview = preview(project.getId(), dev.getId(), doc);

        mockMvc.perform(multipart("/api/projects/{id}/http-rules/import/openapi/execute", project.getId())
                        .file(file(doc + " "))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(dev.getId()))
                        .param("specHash", preview.get("specHash").asText())
                        .param("include", "GET /x"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SPEC_HASH_MISMATCH"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("重新预览")));

        mockMvc.perform(multipart("/api/projects/{id}/http-rules/import/openapi/execute", project.getId())
                        .file(file(doc))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(dev.getId()))
                        .param("specHash", preview.get("specHash").asText()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMPORT_VALIDATION_FAILED"));
        assertThat(rules(project, dev)).isEmpty();
    }

    @Test
    void productionEnvironmentIsRejected() throws Exception {
        Project project = project("OAPROD");
        Environment production = environment(project, "prod", true);

        mockMvc.perform(multipart("/api/projects/{id}/http-rules/import/openapi/preview", project.getId())
                        .file(file(docWithPath("/x", "{\"ok\":true}")))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(production.getId())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("生产环境禁止")));
    }

    @Test
    void environmentFromAnotherProjectIsRejected() throws Exception {
        Project project = project("OAENV1");
        Project other = project("OAENV2");
        Environment foreign = environment(other, "dev", false);

        mockMvc.perform(multipart("/api/projects/{id}/http-rules/import/openapi/preview", project.getId())
                        .file(file(docWithPath("/x", "{\"ok\":true}")))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(foreign.getId())))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode preview(Long projectId, Long environmentId, String doc) throws Exception {
        MvcResult result = mockMvc.perform(
                        multipart("/api/projects/{id}/http-rules/import/openapi/preview", projectId)
                                .file(file(doc))
                                .header("Host", "localhost")
                                .param("environmentId", String.valueOf(environmentId))
                                .param("includeMatchConditions", "true"))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private JsonNode execute(Long projectId, Long environmentId, String doc, String hash,
                             String strategy, List<String> include) throws Exception {
        var request = multipart("/api/projects/{id}/http-rules/import/openapi/execute", projectId)
                .file(file(doc))
                .header("Host", "localhost")
                .param("environmentId", String.valueOf(environmentId))
                .param("specHash", hash)
                .param("conflictStrategy", strategy);
        request.param("include", include.toArray(String[]::new));
        MvcResult result = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private MockMultipartFile file(String content) {
        return new MockMultipartFile("file", "spec.json", "application/json",
                content.getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode row(JsonNode preview, String key) {
        for (JsonNode row : preview.get("rows")) {
            if (key.equals(row.get("key").asText())) {
                return row;
            }
        }
        throw new AssertionError("preview row not found: " + key);
    }

    private List<HttpMockRule> rules(Project project, Environment environment) {
        return httpRuleService.list(project.getId(), environment.getCode());
    }

    private String docWithPingBody(String bodyJson) {
        return """
                {"openapi":"3.0.0","paths":{"/ping":{"get":{"responses":{"200":{
                  "content":{"application/json":{"example":%s}}}}}}}}
                """.formatted(bodyJson);
    }

    private String docWithPath(String path, String bodyJson) {
        return """
                {"openapi":"3.0.0","paths":{"%s":{"get":{"responses":{"200":{
                  "content":{"application/json":{"example":%s}}}}}}}}
                """.formatted(path, bodyJson);
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private Environment environment(Project project, String code, boolean production) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, production));
    }
}
