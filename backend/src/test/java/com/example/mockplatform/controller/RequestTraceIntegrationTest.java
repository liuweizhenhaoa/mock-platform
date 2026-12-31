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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 命中追踪（R28）：未命中响应直接给出最接近候选与提示（不再静默 404），
 * 并可用追踪号还原「命中了哪条 / 为何没命中」（{@code GET /api/projects/{id}/trace/{traceId}}）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:requesttrace;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class RequestTraceIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;

    @Test
    void missResponseCarriesCandidatesAndTraceExplainsIt() throws Exception {
        Fixture f = fixture("TRMISS");
        long queryRuleId = createRule(f, "{\"name\":\"按页查询订单\",\"path\":\"/orders/list\",\"method\":\"GET\","
                + "\"matchQuery\":{\"page\":\"1\"},\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"ok\\\":true}\",\"priority\":5,\"enabled\":true,"
                + "\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");
        long headerRuleId = createRule(f, "{\"name\":\"租户头规则\",\"path\":\"/orders/list\",\"method\":\"GET\","
                + "\"matchHeaders\":{\"X-Tenant\":\"acme\"},\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"ok\\\":true}\",\"priority\":1,\"enabled\":true,"
                + "\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");

        // 未命中：既不带 page=1 也不带 X-Tenant → 404，但响应体带候选与提示
        MvcResult miss = mockMvc.perform(get("/mock/" + f.project().getCode() + "/orders/list")
                        .header("Host", "localhost").header("X-Mock-Env", "dev")
                        .header("X-Trace-Id", "cli-trace-miss-1"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Mock-Result", "MISS"))
                .andExpect(header().string("X-Mock-Miss-Reason", "QUERY_MISMATCH"))
                .andExpect(header().string("X-Mock-Candidate-Count", "2"))
                .andExpect(jsonPath("$.matched").value(false))
                .andExpect(jsonPath("$.missReason").value("QUERY_MISMATCH"))
                .andExpect(jsonPath("$.fallbackToReal").value(true))
                .andExpect(jsonPath("$.candidateTotal").value(2))
                .andExpect(jsonPath("$.candidates", hasSize(2)))
                .andExpect(jsonPath("$.candidates[0].ruleId").value(queryRuleId))
                .andExpect(jsonPath("$.candidates[0].failedCount").value(1))
                .andExpect(jsonPath("$.candidates[0].failedConditions[0].type").value("QUERY"))
                .andExpect(jsonPath("$.candidates[0].firstFailure", containsString("查询参数")))
                .andExpect(jsonPath("$.candidates[1].ruleId").value(headerRuleId))
                .andExpect(jsonPath("$.candidates[1].failedConditions[0].type").value("HEADER"))
                .andExpect(jsonPath("$.hint", containsString("未命中任何规则")))
                .andExpect(jsonPath("$.hint", containsString("最接近的是 #" + queryRuleId)))
                .andReturn();
        JsonNode missBody = JSON.readTree(miss.getResponse().getContentAsString(StandardCharsets.UTF_8));
        String traceId = miss.getResponse().getHeader("X-Mock-Trace-Id");
        assertThat(traceId).isNotBlank();
        assertThat(missBody.get("traceId").asText()).isEqualTo(traceId);
        assertThat(missBody.get("hint").asText()).contains("回退真实服务");

        // 追踪解释：按平台追踪号还原未命中原委
        MvcResult trace = mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), traceId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andExpect(jsonPath("$.clientTraceId").value("cli-trace-miss-1"))
                .andExpect(jsonPath("$.outcome").value("MISS"))
                .andExpect(jsonPath("$.matched").value(false))
                .andExpect(jsonPath("$.missReason").value("QUERY_MISMATCH"))
                .andExpect(jsonPath("$.missReasonLabel", containsString("Query 参数")))
                .andExpect(jsonPath("$.fallbackToReal").value(true))
                .andExpect(jsonPath("$.type").value("HTTP"))
                .andExpect(jsonPath("$.candidatesTotal").value(2))
                .andExpect(jsonPath("$.candidates", hasSize(2)))
                .andExpect(jsonPath("$.explanation.outcome").value("MISS"))
                .andExpect(jsonPath("$.explanation.title", containsString("未命中任何规则")))
                .andExpect(jsonPath("$.explanation.detail", containsString("最接近的候选是 #" + queryRuleId)))
                .andExpect(jsonPath("$.explanation.detail", containsString("缺少查询参数 page")))
                .andExpect(jsonPath("$.explanation.nearest", hasSize(2)))
                .andExpect(jsonPath("$.explanation.nearest[0].ruleId").value(queryRuleId))
                .andExpect(jsonPath("$.explanation.nearest[0].failedCount").value(1))
                .andReturn();
        JsonNode traceBody = JSON.readTree(trace.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(traceBody.get("logId").asLong()).isPositive();
        assertThat(traceBody.get("path").asText()).contains("/orders/list");

        // 同一请求的调用方 X-Trace-Id 也能查到同一条追踪
        mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), "cli-trace-miss-1")
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traceId").value(traceId))
                .andExpect(jsonPath("$.requestedTraceId").value("cli-trace-miss-1"))
                .andExpect(jsonPath("$.outcome").value("MISS"));
    }

    @Test
    void hitTraceExplainsMatchedRuleAndEmptyEnvOrUnknownTraceBehave() throws Exception {
        Fixture f = fixture("TRHIT");
        long ruleId = createRule(f, "{\"name\":\"按页查询订单\",\"path\":\"/orders/list\",\"method\":\"GET\","
                + "\"matchQuery\":{\"page\":\"1\"},\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"ok\\\":true}\",\"priority\":5,\"enabled\":true,"
                + "\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");

        MvcResult hit = mockMvc.perform(get("/mock/" + f.project().getCode() + "/orders/list?page=1")
                        .header("Host", "localhost").header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Rule-Id", String.valueOf(ruleId)))
                .andReturn();
        String traceId = hit.getResponse().getHeader("X-Mock-Trace-Id");
        assertThat(traceId).isNotBlank();

        mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), traceId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("HIT"))
                .andExpect(jsonPath("$.matched").value(true))
                .andExpect(jsonPath("$.ruleId").value(ruleId))
                .andExpect(jsonPath("$.ruleName").value("按页查询订单"))
                .andExpect(jsonPath("$.fallbackToReal").value(false))
                .andExpect(jsonPath("$.candidates[0].matched").value(true))
                .andExpect(jsonPath("$.candidates[0].failedConditions", hasSize(0)))
                .andExpect(jsonPath("$.explanation.outcome").value("HIT"))
                .andExpect(jsonPath("$.explanation.title", containsString("命中规则 #" + ruleId)))
                .andExpect(jsonPath("$.explanation.detail", containsString("按页查询订单")))
                .andExpect(jsonPath("$.explanation.nearest", hasSize(0)));

        // 空环境（无任何规则）未命中：候选为空但仍有提示与原因
        Environment emptyEnv = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("empty", "empty env", null, false));
        mockMvc.perform(get("/mock/" + f.project().getCode() + "/orders/list")
                        .header("Host", "localhost").header("X-Mock-Env", "empty"))
                .andExpect(status().isNotFound())
                .andExpect(header().string("X-Mock-Miss-Reason", "NO_RULE"))
                .andExpect(header().string("X-Mock-Candidate-Count", "0"))
                .andExpect(jsonPath("$.candidates", hasSize(0)))
                .andExpect(jsonPath("$.candidateTotal").value(0))
                .andExpect(jsonPath("$.hint", containsString("没有生效规则")));
        mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), traceId)
                        .header("Host", "localhost"))
                .andExpect(jsonPath("$.outcome").value("HIT")); // 原命中追踪不受影响
        assertThat(emptyEnv.getId()).isNotNull();

        // 未知追踪号 404；超长 400
        mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), "no-such-trace-xyz")
                        .header("Host", "localhost"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message", containsString("未找到追踪号")));
        mockMvc.perform(get("/api/projects/{id}/trace/{traceId}", f.project().getId(), "x".repeat(129))
                        .header("Host", "localhost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("追踪号最长 128 个字符")));
    }

    // ------------------------------------------------------------------ helpers

    private record Fixture(Project project, Environment env) {
    }

    private Fixture fixture(String code) {
        Project project = projectService.create(new ProjectRequest(
                code + (System.nanoTime() % 100_000L), code + " test", null));
        Environment env = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "dev env", null, false));
        return new Fixture(project, env);
    }

    private long createRule(Fixture f, String payload) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", f.project().getId())
                        .header("Host", "localhost").contentType("application/json").content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }
}
