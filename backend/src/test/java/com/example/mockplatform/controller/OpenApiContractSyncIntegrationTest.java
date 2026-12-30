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

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Contract sync behaviour: missing rules are created idempotently, drift only overwrites when
 * opted in, foreign rules and stale (disabled/expired) matches always land in pendingReview,
 * document-extra rules are disabled rather than deleted, and production stays unreachable.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:contract-sync;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class OpenApiContractSyncIntegrationTest {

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
    void createsMissingRulesAndRepeatsCleanly() throws Exception {
        Project project = project("CSYNC");
        Environment dev = environment(project, "dev", false);
        String doc = doc("""
                "/ping": {"get": {"responses": {"200": {"content": {"application/json": \
                {"example": {"pong": true}}}}}}},
                "/orders/{id}": {"get": {"responses": {"200": {"content": {"application/json": \
                {"example": {"orderId": 7}}}}}}}
                """);

        JsonNode first = sync(project, dev, doc, true, false, false);
        assertThat(first.get("summary").get("created").asInt()).isEqualTo(2);
        assertThat(first.get("summary").get("covered").asInt()).isZero();
        assertThat(first.get("created").get(0).get("ruleId").asLong()).isPositive();
        List<HttpMockRule> rules = httpRuleService.list(project.getId(), "dev");
        assertThat(rules).hasSize(2);
        assertThat(rules).allSatisfy(rule -> {
            assertThat(rule.isEnabled()).isTrue();
            assertThat(rule.getExpiresAt()).isNull();
        });

        mockMvc.perform(get("/mock/" + project.getCode() + "/ping")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pong").value(true));

        JsonNode second = sync(project, dev, doc, true, false, false);
        assertThat(second.get("summary").get("created").asInt()).isZero();
        assertThat(second.get("summary").get("covered").asInt()).isEqualTo(2);
        assertThat(second.get("summary").get("pendingReview").asInt()).isZero();
    }

    @Test
    void wildcardRuleCountsAsCoveredAndIsNotDuplicated() throws Exception {
        Project project = project("CSWILD");
        Environment dev = environment(project, "dev", false);
        createRule(project, dev, "前缀兜底", "/api/**", "ANY", "{\"fallback\":true}");
        JsonNode result = sync(project, dev,
                doc("\"/api/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                        + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}"),
                true, false, false);
        assertThat(result.get("summary").get("created").asInt()).isZero();
        assertThat(result.get("summary").get("covered").asInt()).isEqualTo(1);
        assertThat(httpRuleService.list(project.getId(), "dev")).hasSize(1);
    }

    @Test
    void driftUpdatesOnlyWhenOptedIn() throws Exception {
        Project project = project("CDRIFT");
        Environment dev = environment(project, "dev", false);
        String v1 = doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}");
        sync(project, dev, v1, true, false, false);
        String v2 = doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                + "{\"application/json\": {\"example\": {\"pong\": \"v2\"}}}}}}}");

        JsonNode previewOnly = sync(project, dev, v2, true, false, false);
        assertThat(previewOnly.get("summary").get("updated").asInt()).isZero();
        assertThat(previewOnly.get("summary").get("pendingReview").asInt()).isEqualTo(1);
        JsonNode driftItem = previewOnly.get("pendingReview").get(0);
        assertThat(driftItem.get("type").asText()).isEqualTo("drift");
        assertThat(driftItem.get("ruleId").asLong()).isPositive();
        assertThat(currentBody(project, dev)).contains("pong");
        assertThat(currentBody(project, dev)).doesNotContain("v2");

        JsonNode applied = sync(project, dev, v2, true, true, false);
        assertThat(applied.get("summary").get("updated").asInt()).isEqualTo(1);
        assertThat(applied.get("updated").get(0).get("ruleId").asLong())
                .isEqualTo(driftItem.get("ruleId").asLong());
        assertThat(currentBody(project, dev)).contains("v2");

        JsonNode settled = sync(project, dev, v2, true, true, false);
        assertThat(settled.get("summary").get("updated").asInt()).isZero();
        assertThat(settled.get("summary").get("covered").asInt()).isEqualTo(1);
    }

    @Test
    void foreignOwnerRulesAreNeverRewritten() throws Exception {
        Project project = project("CFOREIGN");
        Environment dev = environment(project, "dev", false);
        createRule(project, dev, "他人的 ping", "/ping", "GET", "{\"mine\":false}");
        HttpMockRule foreign = httpRuleService.list(project.getId(), "dev").get(0);
        foreign.setCreatedBy("someone-else");
        ruleRepository.save(foreign);

        JsonNode result = sync(project, dev,
                doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                        + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}"),
                true, true, true);
        assertThat(result.get("summary").get("updated").asInt()).isZero();
        assertThat(result.get("summary").get("created").asInt()).isZero();
        assertThat(result.get("pendingReview").get(0).get("type").asText()).isEqualTo("foreign-rule");
        Optional<HttpMockRule> stored = ruleRepository.findById(foreign.getId());
        assertThat(stored).isPresent();
        assertThat(stored.get().getResponseBody()).contains("mine");
        assertThat(stored.get().isEnabled()).isTrue();
    }

    @Test
    void disabledOnlyMatchGoesToPendingReviewNotReEnabled() throws Exception {
        Project project = project("CSTALE");
        Environment dev = environment(project, "dev", false);
        createRule(project, dev, "被停用的 ping", "/ping", "GET", "{\"pong\":true}");
        HttpMockRule stale = httpRuleService.list(project.getId(), "dev").get(0);
        httpRuleService.setState(stale.getId(), false, null, "test-disable");

        JsonNode result = sync(project, dev,
                doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                        + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}"),
                true, true, false);
        assertThat(result.get("summary").get("created").asInt()).isZero();
        assertThat(result.get("pendingReview").get(0).get("type").asText()).isEqualTo("stale-rule");
        assertThat(ruleRepository.findById(stale.getId()).orElseThrow().isEnabled()).isFalse();
    }

    @Test
    void disableExtraStopsOutOfDocRulesWithoutDeleting() throws Exception {
        Project project = project("CEXTRA");
        Environment dev = environment(project, "dev", false);
        createRule(project, dev, "文档内 ping", "/ping", "GET", "{\"pong\":true}");
        createRule(project, dev, "临时规则", "/tmp-only", "GET", "{\"temp\":true}");

        JsonNode result = sync(project, dev,
                doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                        + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}"),
                true, false, true);
        assertThat(result.get("summary").get("disabled").asInt()).isEqualTo(1);
        assertThat(result.get("disabled").get(0).get("path").asText()).isEqualTo("/tmp-only");
        List<HttpMockRule> after = httpRuleService.list(project.getId(), "dev");
        assertThat(after).hasSize(2);
        HttpMockRule temp = after.stream()
                .filter(rule -> "/tmp-only".equals(rule.getPath())).findFirst().orElseThrow();
        assertThat(temp.isEnabled()).isFalse();
        HttpMockRule ping = after.stream()
                .filter(rule -> "/ping".equals(rule.getPath())).findFirst().orElseThrow();
        assertThat(ping.isEnabled()).isTrue();

        JsonNode again = sync(project, dev,
                doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                        + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}"),
                true, false, true);
        assertThat(again.get("summary").get("disabled").asInt()).isZero();
    }

    @Test
    void requiresAtLeastOneActionAndRejectsProduction() throws Exception {
        Project project = project("CGUARD");
        Environment dev = environment(project, "dev", false);
        String doc = doc("\"/ping\": {\"get\": {\"responses\": {\"200\": {\"content\": "
                + "{\"application/json\": {\"example\": {\"pong\": true}}}}}}}");
        mockMvc.perform(multipart("/api/projects/{id}/http-rules/contract/sync", project.getId())
                        .file(file(doc))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(dev.getId()))
                        .param("createMissing", "false"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMPORT_VALIDATION_FAILED"));
        assertThat(httpRuleService.list(project.getId(), "dev")).isEmpty();

        Environment prod = environment(project, "prod", true);
        mockMvc.perform(multipart("/api/projects/{id}/http-rules/contract/sync", project.getId())
                        .file(file(doc))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(prod.getId()))
                        .param("createMissing", "true"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(multipart("/api/projects/{id}/http-rules/contract/sync", project.getId())
                        .file(file("{ not json"))
                        .header("Host", "localhost")
                        .param("environmentId", String.valueOf(dev.getId())))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode sync(Project project, Environment environment, String doc,
                          boolean createMissing, boolean updateChanged, boolean disableExtra)
            throws Exception {
        MvcResult result = mockMvc.perform(
                        multipart("/api/projects/{id}/http-rules/contract/sync", project.getId())
                                .file(file(doc))
                                .header("Host", "localhost")
                                .param("environmentId", String.valueOf(environment.getId()))
                                .param("createMissing", String.valueOf(createMissing))
                                .param("updateChanged", String.valueOf(updateChanged))
                                .param("disableExtra", String.valueOf(disableExtra)))
                .andExpect(status().isOk())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray());
    }

    private void createRule(Project project, Environment environment, String name, String path,
                            String method, String body) throws Exception {
        String payload = """
                {"name":"%s","path":"%s","method":"%s","statusCode":200,
                 "contentType":"application/json","responseBody":%s,
                 "priority":50,"enabled":true,"environmentId":%d,"permanent":true}
                """.formatted(name, path, method, JSON.writeValueAsString(body), environment.getId());
        mockMvc.perform(post("/api/projects/{id}/http-rules", project.getId())
                        .header("Host", "localhost")
                        .contentType("application/json")
                        .content(payload))
                .andExpect(status().isCreated());
    }

    private String currentBody(Project project, Environment environment) {
        return httpRuleService.list(project.getId(), environment.getCode()).get(0).getResponseBody();
    }

    private MockMultipartFile file(String content) {
        return new MockMultipartFile("file", "spec.json", "application/json",
                content.getBytes(StandardCharsets.UTF_8));
    }

    private String doc(String pathsBody) {
        return "{\"openapi\":\"3.0.0\",\"paths\":{" + pathsBody + "}}";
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
