package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 重复规则检测（R33）：同一环境同接口下——匹配条件完全相同（含请求头名大小写、JSON 字段顺序不敏感）
 * 报 IDENTICAL；更宽且优先级更高的规则遮蔽条件更严的规则报 SHADOWED；条件不同但响应配置完全相同报
 * SAME_RESPONSE；停用规则不参与；不同环境互不影响；缺环境 400；只读。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ruleduplicates;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleDuplicateIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;

    @Test
    void detectsIdenticalShadowedAndSameResponseRules() throws Exception {
        Project project = projectService.create(new ProjectRequest(
                "DUP" + (System.nanoTime() % 100_000L), "duplicate rules test", null));
        Long projectId = project.getId();
        Environment dev = projectService.createEnvironment(projectId,
                new EnvironmentRequest("dev", "dev env", null, false));
        Environment ops = projectService.createEnvironment(projectId,
                new EnvironmentRequest("ops", "ops env", null, false));

        // /dup：条件完全相同，优先级高的 R1 先命中，R2 永不命中
        long r1 = createRule(projectId, dev.getId(), "重复一号", "/dup", 10, "{\"v\":1}", "");
        long r2 = createRule(projectId, dev.getId(), "重复二号", "/dup", 5, "{\"v\":2}", "");
        // 停用规则不参与检测
        createRule(projectId, dev.getId(), "停用重复", "/dup", 1, "{\"v\":3}", ",\"enabled\":false");
        // /shadow：R3 无条件且优先级更高，R4 带请求头条件，满足 R4 的请求必先被 R3 命中
        long r3 = createRule(projectId, dev.getId(), "宽规则", "/shadow", 10, "{\"shadow\":false}", "");
        long r4 = createRule(projectId, dev.getId(), "窄规则", "/shadow", 6, "{\"shadow\":true}",
                ",\"matchHeaders\":{\"x-flag\":\"1\"}");
        // /same：条件不同、响应完全相同
        long r5 = createRule(projectId, dev.getId(), "同响应一", "/same", 10, "{\"same\":true}",
                ",\"matchHeaders\":{\"x-a\":\"1\"}");
        long r6 = createRule(projectId, dev.getId(), "同响应二", "/same", 5, "{\"same\":true}",
                ",\"matchHeaders\":{\"x-b\":\"2\"}");
        // /clean：条件不同、响应不同，无问题
        createRule(projectId, dev.getId(), "干净一", "/clean", 10, "{\"c\":1}",
                ",\"matchHeaders\":{\"x-one\":\"1\"}");
        createRule(projectId, dev.getId(), "干净二", "/clean", 5, "{\"c\":2}",
                ",\"matchHeaders\":{\"x-two\":\"2\"}");
        // /case：请求头名大小写不同、响应体 JSON 字段顺序不同，仍算完全相同
        long r11 = createRule(projectId, dev.getId(), "大小写一", "/case", 10,
                "{\"a\":1,\"b\":2}", ",\"matchHeaders\":{\"X-Key\":\"1\"}");
        long r12 = createRule(projectId, dev.getId(), "大小写二", "/case", 5,
                "{\"b\":2,\"a\":1}", ",\"matchHeaders\":{\"x-key\":\"1\"}");
        // /body：JSON 请求体字段顺序不同仍算完全相同
        long r13 = createRule(projectId, dev.getId(), "体一", "/body", 10, "{\"ok\":true}",
                ",\"bodyMatchType\":\"JSON\",\"bodyMatchValue\":\"{\\\"a\\\":1,\\\"b\\\":2}\"");
        long r14 = createRule(projectId, dev.getId(), "体二", "/body", 5, "{\"ok\":false}",
                ",\"bodyMatchType\":\"JSON\",\"bodyMatchValue\":\"{\\\"b\\\":2,\\\"a\\\":1}\"");
        // 另一环境只有一条规则，互不影响
        createRule(projectId, ops.getId(), "其他环境", "/dup", 10, "{\"v\":1}", "");

        mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("dev"))
                .andExpect(jsonPath("$.summary.rules").value(13))
                .andExpect(jsonPath("$.summary.active").value(12))
                .andExpect(jsonPath("$.summary.inactive").value(1))
                .andExpect(jsonPath("$.summary.groups").value(5))
                .andExpect(jsonPath("$.summary.identical").value(3))
                .andExpect(jsonPath("$.summary.shadowed").value(1))
                .andExpect(jsonPath("$.summary.sameResponse").value(1))
                .andExpect(jsonPath("$.summary.findings").value(5))
                .andExpect(jsonPath("$.summary.clean").value(false))
                .andExpect(jsonPath("$.groups", hasSize(5)));

        MvcResult result = mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        JsonNode dup = group(body, "/dup");
        assertThat(dup).isNotNull();
        assertThat(dup.get("ruleCount").asInt()).isEqualTo(2);
        assertThat(dup.get("targetHost") == null || dup.get("targetHost").isNull()).isTrue();
        JsonNode dupFinding = dup.get("findings").get(0);
        assertThat(dupFinding.get("type").asText()).isEqualTo("IDENTICAL");
        assertThat(dupFinding.get("level").asText()).isEqualTo("warn");
        assertThat(dupFinding.get("winner").get("ruleId").asLong()).isEqualTo(r1);
        assertThat(dupFinding.get("target").get("ruleId").asLong()).isEqualTo(r2);
        assertThat(dupFinding.get("winner").get("priority").asInt()).isEqualTo(10);
        assertThat(dupFinding.get("winner").get("conditionSummary").asText()).isEqualTo("无条件（同接口最宽）");
        assertThat(dupFinding.get("reason").asText()).contains("#" + r1).contains("#" + r2);
        assertThat(dupFinding.get("suggestion").asText()).contains("#" + r2);

        JsonNode shadow = group(body, "/shadow");
        assertThat(shadow.get("findings")).hasSize(1);
        JsonNode shadowFinding = shadow.get("findings").get(0);
        assertThat(shadowFinding.get("type").asText()).isEqualTo("SHADOWED");
        assertThat(shadowFinding.get("winner").get("ruleId").asLong()).isEqualTo(r3);
        assertThat(shadowFinding.get("target").get("ruleId").asLong()).isEqualTo(r4);
        assertThat(shadowFinding.get("target").get("conditionSummary").asText()).contains("Header").contains("x-flag");
        assertThat(shadowFinding.get("suggestion").asText()).contains("优先级");

        JsonNode same = group(body, "/same");
        assertThat(same.get("findings")).hasSize(1);
        JsonNode sameFinding = same.get("findings").get(0);
        assertThat(sameFinding.get("type").asText()).isEqualTo("SAME_RESPONSE");
        assertThat(sameFinding.get("level").asText()).isEqualTo("info");
        assertThat(sameFinding.get("winner").get("ruleId").asLong()).isEqualTo(r5);
        assertThat(sameFinding.get("target").get("ruleId").asLong()).isEqualTo(r6);
        assertThat(sameFinding.get("reason").asText()).contains("响应配置完全相同");

        assertThat(group(body, "/clean")).isNull();

        JsonNode caseGroup = group(body, "/case");
        assertThat(caseGroup.get("findings")).hasSize(1);
        assertThat(caseGroup.get("findings").get(0).get("type").asText()).isEqualTo("IDENTICAL");
        assertThat(caseGroup.get("findings").get(0).get("winner").get("ruleId").asLong()).isEqualTo(r11);
        assertThat(caseGroup.get("findings").get(0).get("target").get("ruleId").asLong()).isEqualTo(r12);

        JsonNode bodyGroup = group(body, "/body");
        assertThat(bodyGroup.get("findings")).hasSize(1);
        assertThat(bodyGroup.get("findings").get(0).get("type").asText()).isEqualTo("IDENTICAL");
        assertThat(bodyGroup.get("findings").get(0).get("winner").get("ruleId").asLong()).isEqualTo(r13);
        assertThat(bodyGroup.get("findings").get(0).get("target").get("ruleId").asLong()).isEqualTo(r14);

        // 另一环境干净且只统计自己的规则
        mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId)
                        .param("environment", "ops").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.rules").value(1))
                .andExpect(jsonPath("$.summary.active").value(1))
                .andExpect(jsonPath("$.summary.groups").value(0))
                .andExpect(jsonPath("$.summary.clean").value(true))
                .andExpect(jsonPath("$.groups", hasSize(0)));

        // 缺 environment 400，未知环境 404
        mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId).header("Host", "localhost"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId)
                        .param("environment", "nope").header("Host", "localhost"))
                .andExpect(status().isNotFound());

        // 只读：规则数量与关键字段未被检测改写
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(13)));
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id == " + r2 + ")].priority").value(org.hamcrest.Matchers.contains(5)))
                .andExpect(jsonPath("$[?(@.id == " + r2 + ")].enabled").value(org.hamcrest.Matchers.contains(true)));
    }

    private JsonNode group(JsonNode body, String path) {
        for (JsonNode group : body.get("groups")) {
            if (path.equals(group.get("path").asText())) {
                return group;
            }
        }
        return null;
    }

    private long createRule(Long projectId, Long environmentId, String name, String path, int priority,
                            String responseBody, String extraFields) throws Exception {
        String payload = "{\"name\":\"" + name + "\",\"path\":\"" + path + "\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":"
                + quote(responseBody) + ",\"priority\":" + priority + ",\"environmentId\":" + environmentId
                + ",\"permanent\":true" + extraFields + "}";
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "localhost").contentType("application/json").content(payload))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.path").value(path))
                .andReturn();
        JsonNode created = JSON.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        return created.get("id").asLong();
    }

    private String quote(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
