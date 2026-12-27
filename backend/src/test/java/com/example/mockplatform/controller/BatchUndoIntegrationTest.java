package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 批量回滚收尾（backlog #5）：applied 批次拿到 undoBatchId，预览给出改前/现在与范围外漂移，
 * 回滚只还原范围内字段、跳过已删除规则、批次消耗后不可重复回滚；dryRun 不产生可回滚批次。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:batch-undo;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class BatchUndoIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService ruleService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void responseBatchUndoRestoresScopeAndKeepsLaterEdits() throws Exception {
        Project project = project("UNDORSP");
        Environment dev = environment(project, "dev", false);
        HttpMockRule a = ruleService.create(project.getId(),
                rule("undo a", "/api/undo-a", "GET", dev.getId(), 200, "{\"a\":1}"));
        HttpMockRule b = ruleService.create(project.getId(),
                rule("undo b", "/api/undo-b", "GET", dev.getId(), 201, "{\"b\":2}"));

        // dryRun 不写库，也不产生可回滚批次。
        JsonNode dry = postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "statusCode", 503, "contentType", "application/json",
                "responseBody", "{\"down\":true}", "dryRun", true)), 200);
        assertThat(dry.hasNonNull("undoBatchId")).isFalse();

        JsonNode committed = postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "statusCode", 503, "contentType", "application/json",
                "responseBody", "{\"down\":true}", "delayMs", 5,
                "faultInjection", Map.of("mode", "timeout", "holdMs", 2000))), 200);
        String batchId = committed.get("undoBatchId").asText();
        assertThat(batchId).isNotBlank();
        assertThat(ruleRepository.findById(a.getId()).orElseThrow().getStatusCode()).isEqualTo(503);

        // 批量之后再单独改名，回滚必须保住这个后续编辑（响应字段保持批量后的值，只动名字）。
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        ruleService.update(a.getId(), new HttpRuleRequest(
                        "undo a renamed", "/api/undo-a", "GET", null, null, "NONE", null,
                        503, "application/json", "{\"down\":true}", null, 5, 0, true,
                        dev.getId(), null, true, null, null, null, null, null,
                        new com.example.mockplatform.dto.FaultInjection("timeout", 2000)),
                false, "手动改名");
        SecurityContextHolder.clearContext();

        JsonNode preview = postJson(project.getId(), "/batch/undo/preview",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 200);
        assertThat(preview.get("scope").asText()).isEqualTo("RESPONSE");
        assertThat(preview.get("restorable").asInt()).isEqualTo(2);
        assertThat(preview.get("missing").asInt()).isZero();
        JsonNode rowA = preview.get("rows").get(0);
        assertThat(rowA.get("status").asText()).isEqualTo("RESTORABLE");
        assertThat(rowA.get("beforeSummary").asText()).contains("200");
        assertThat(rowA.get("currentSummary").asText()).contains("503").contains("故障 timeout 2000ms");
        assertThat(rowA.get("otherChangedFields").toString()).contains("名称");

        JsonNode undone = postJson(project.getId(), "/batch/undo",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 200);
        assertThat(undone.get("affected").asInt()).isEqualTo(2);
        assertThat(undone.get("skippedMissing").asInt()).isZero();

        HttpMockRule reloadedA = ruleRepository.findById(a.getId()).orElseThrow();
        HttpMockRule reloadedB = ruleRepository.findById(b.getId()).orElseThrow();
        assertThat(reloadedA.getStatusCode()).isEqualTo(200);
        assertThat(reloadedA.getResponseBody()).isEqualTo("{\"a\":1}");
        assertThat(reloadedA.getDelayMs()).isZero();
        assertThat(reloadedA.getFaultInjection()).isNull();
        assertThat(reloadedA.getName()).isEqualTo("undo a renamed");
        assertThat(reloadedB.getStatusCode()).isEqualTo(201);
        assertThat(reloadedB.getResponseBody()).isEqualTo("{\"b\":2}");

        // 批次已消耗：再次回滚 / 预览都按「不存在或已过期」拒绝。
        JsonNode again = postJson(project.getId(), "/batch/undo",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 400);
        assertThat(again.toString()).contains("回滚批次不存在或已过期");
        postJson(project.getId(), "/batch/undo/preview",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 400);
    }

    @Test
    void conditionsBatchUndoRestoresConditionsAndSkipsDeletedRules() throws Exception {
        Project project = project("UNDOCOND");
        Environment dev = environment(project, "dev", false);
        MatchCondition base = new MatchCondition("HEADER", "X-Base", "equals", TextNode.valueOf("1"));
        HttpMockRule a = ruleService.create(project.getId(),
                ruleWithConditions("undo c a", "/api/undo-ca", "GET", dev.getId(), List.of(base)));
        HttpMockRule b = ruleService.create(project.getId(),
                ruleWithConditions("undo c b", "/api/undo-cb", "GET", dev.getId(), List.of(base)));

        JsonNode applied = postJson(project.getId(), "/batch/conditions", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "conditions", List.of(Map.of("source", "HEADER", "field", "X-Case",
                        "operator", "equals", "value", "v1")))), 200);
        String batchId = applied.get("undoBatchId").asText();
        assertThat(JSON.readTree(ruleRepository.findById(a.getId()).orElseThrow().getMatchConditions()))
                .hasSize(2);

        // 批量之后同事删掉了一条：预览标 RULE_MISSING，回滚跳过而不是整体失败。
        ruleRepository.deleteById(b.getId());

        JsonNode preview = postJson(project.getId(), "/batch/undo/preview",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 200);
        assertThat(preview.get("scope").asText()).isEqualTo("CONDITIONS");
        assertThat(preview.get("restorable").asInt()).isEqualTo(1);
        assertThat(preview.get("missing").asInt()).isEqualTo(1);
        assertThat(preview.get("rows").get(0).get("beforeSummary").asText()).contains("1 个条件");
        assertThat(preview.get("rows").get(0).get("currentSummary").asText()).contains("2 个条件");
        assertThat(preview.get("rows").get(1).get("status").asText()).isEqualTo("RULE_MISSING");

        JsonNode undone = postJson(project.getId(), "/batch/undo",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 200);
        assertThat(undone.get("affected").asInt()).isEqualTo(1);
        assertThat(undone.get("skippedMissing").asInt()).isEqualTo(1);
        JsonNode restored = JSON.readTree(ruleRepository.findById(a.getId()).orElseThrow().getMatchConditions());
        assertThat(restored).hasSize(1);
        assertThat(restored.get(0).get("field").asText()).isEqualTo("X-Base");
    }

    @Test
    void undoRejectsUnknownBatchBlankIdAndForeignProject() throws Exception {
        Project mine = project("UNDOGUEST");
        environment(mine, "dev", false);
        postJson(mine.getId(), "/batch/undo/preview",
                JSON.writeValueAsString(Map.of("batchId", "no-such-batch")), 400);
        postJson(mine.getId(), "/batch/undo", JSON.writeValueAsString(Map.of("batchId", "  ")), 400);

        // 批次属于另一个项目时不能借道回滚。
        Project other = project("UNDOOWNER");
        Environment dev = environment(other, "dev", false);
        HttpMockRule foreign = ruleService.create(other.getId(),
                rule("foreign", "/api/foreign", "GET", dev.getId(), 200, "{\"x\":1}"));
        JsonNode applied = postJson(other.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(foreign.getId()),
                "statusCode", 500, "contentType", "application/json",
                "responseBody", "{\"broken\":true}")), 200);
        String batchId = applied.get("undoBatchId").asText();
        postJson(mine.getId(), "/batch/undo/preview",
                JSON.writeValueAsString(Map.of("batchId", batchId)), 404);
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode postJson(Long projectId, String suffix, String body, int expectedStatus)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/" + projectId + "/http-rules" + suffix)
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        String responseBody = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus())
                .as("POST %s body=%s response=%s", suffix, body, responseBody)
                .isEqualTo(expectedStatus);
        return responseBody.isBlank() ? JSON.nullNode() : JSON.readTree(responseBody);
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private Environment environment(Project project, String code, boolean production) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, production));
    }

    private HttpRuleRequest rule(String name, String path, String method, Long envId,
                                 int statusCode, String body) {
        return new HttpRuleRequest(name, path, method, null, null, "NONE", null,
                statusCode, "application/json", body, null, 0, 0, true,
                envId, null, true, null, null, null, null, null);
    }

    private HttpRuleRequest ruleWithConditions(String name, String path, String method, Long envId,
                                               List<MatchCondition> conditions) {
        return new HttpRuleRequest(name, path, method, null, null, "NONE", null,
                200, "application/json", "{\"ok\":true}", null, 0, 0, true,
                envId, null, true, null, null, null, null, conditions);
    }
}
