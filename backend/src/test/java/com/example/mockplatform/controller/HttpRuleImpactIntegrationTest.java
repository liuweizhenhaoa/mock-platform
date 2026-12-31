package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.InvocationLogRepository;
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
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 规则影响范围（R30）：停用 / 修改 / 删除前回答「谁在依赖这条规则」——场景引用（含当前生效）、
 * 同接口竞争/接管次序、近 N 小时命中与 trace 证据；只读、不写日志。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ruleimpact;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleImpactIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private InvocationLogRepository logRepository;

    @Test
    void impactShowsScenariosCompetitorsTrafficAndReadOnly() throws Exception {
        Fixture f = fixture("IMPACT");
        long caseRuleId = createRule(f, "{\"name\":\"支付失败 Case\",\"path\":\"/pay\",\"method\":\"GET\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"declined\"},\"statusCode\":200,"
                + "\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":false}\","
                + "\"priority\":10,\"enabled\":true,\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");
        long fallbackId = createRule(f, "{\"name\":\"支付兜底\",\"path\":\"/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\","
                + "\"priority\":5,\"enabled\":true,\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");
        long lowId = createRule(f, "{\"name\":\"低优先级兜底\",\"path\":\"/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":1}\","
                + "\"priority\":1,\"enabled\":true,\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");
        long disabledHighId = createRule(f, "{\"name\":\"停用的高优先级\",\"path\":\"/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":2}\","
                + "\"priority\":20,\"enabled\":false,\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");
        long otherPathId = createRule(f, "{\"name\":\"别的接口\",\"path\":\"/other\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{}\","
                + "\"priority\":5,\"enabled\":true,\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");

        // 场景未启用前：无头 GET /pay 命中兜底规则（fallback）
        mockMvc.perform(get("/mock/" + f.project().getCode() + "/pay")
                        .header("Host", "localhost").header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Rule-Id", String.valueOf(fallbackId)));

        // 建场景引用 Case 规则并设为当前生效场景：之后 GET /pay 命中 Case 规则
        long scenarioId = createScenario(f, "支付失败", caseRuleId);
        activateScenario(f, scenarioId);
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(get("/mock/" + f.project().getCode() + "/pay")
                            .header("Host", "localhost").header("X-Mock-Env", "dev"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Mock-Rule-Id", String.valueOf(caseRuleId)));
        }
        long logsBefore = logRepository.countByProjectId(f.project().getId());

        // 1) 当前生效场景引用的 Case 规则：HIGH，流量 + 场景 + 竞争规则全部带上
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), caseRuleId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").value(caseRuleId))
                .andExpect(jsonPath("$.ruleName").value("支付失败 Case"))
                .andExpect(jsonPath("$.environment").value("dev"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.riskLevel").value("HIGH"))
                .andExpect(jsonPath("$.riskLabel").value("影响较高"))
                .andExpect(jsonPath("$.summary", containsString("当前生效场景「支付失败」正在引用")))
                .andExpect(jsonPath("$.summary", containsString("近 24 小时命中 2 次")))
                .andExpect(jsonPath("$.traffic.windowHours").value(24))
                .andExpect(jsonPath("$.traffic.hits").value(2))
                .andExpect(jsonPath("$.traffic.faultHits").value(0))
                .andExpect(jsonPath("$.traffic.lastHitAt").isNotEmpty())
                .andExpect(jsonPath("$.traffic.recent", hasSize(2)))
                .andExpect(jsonPath("$.traffic.recent[0].traceId").isNotEmpty())
                .andExpect(jsonPath("$.traffic.recent[0].method").value("GET"))
                .andExpect(jsonPath("$.traffic.recent[0].path").value("/pay"))
                .andExpect(jsonPath("$.scenarios", hasSize(1)))
                .andExpect(jsonPath("$.scenarios[0].id").value(scenarioId))
                .andExpect(jsonPath("$.scenarios[0].name").value("支付失败"))
                .andExpect(jsonPath("$.scenarios[0].current").value(true))
                .andExpect(jsonPath("$.currentScenario.id").value(scenarioId))
                .andExpect(jsonPath("$.currentScenario.name").value("支付失败"))
                .andExpect(jsonPath("$.competitors", hasSize(3)))
                .andExpect(jsonPath("$.competitors[0].ruleId").value(disabledHighId))
                .andExpect(jsonPath("$.competitors[0].evaluatedBefore").value(false))
                .andExpect(jsonPath("$.competitors[1].ruleId").value(fallbackId))
                .andExpect(jsonPath("$.competitors[2].ruleId").value(lowId))
                .andExpect(jsonPath("$.nextActive.ruleId").value(fallbackId))
                .andExpect(jsonPath("$.nextActive.ruleName").value("支付兜底"))
                .andExpect(jsonPath("$.warnings[0]", containsString("近 24 小时命中 2 次")))
                .andExpect(jsonPath("$.warnings[0]", containsString("#" + fallbackId + "「支付兜底」")))
                .andExpect(jsonPath("$.warnings[1]", containsString("当前生效场景「支付失败」引用了这条规则")));

        // 2) 兜底规则：有 1 次命中、被更高优先级 Case 规则先匹配、停用后由低优先级规则接管
        MvcResult fallbackImpact = mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact",
                        f.project().getId(), fallbackId).header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskLevel").value("HIGH"))
                .andExpect(jsonPath("$.traffic.hits").value(1))
                .andExpect(jsonPath("$.scenarios", hasSize(0)))
                .andExpect(jsonPath("$.currentScenario").doesNotExist())
                .andExpect(jsonPath("$.competitors", hasSize(3)))
                .andExpect(jsonPath("$.competitors[0].ruleId").value(disabledHighId))
                .andExpect(jsonPath("$.competitors[1].ruleId").value(caseRuleId))
                .andExpect(jsonPath("$.competitors[1].evaluatedBefore").value(true))
                .andExpect(jsonPath("$.competitors[2].ruleId").value(lowId))
                .andExpect(jsonPath("$.competitors[2].evaluatedBefore").value(false))
                .andExpect(jsonPath("$.nextActive.ruleId").value(lowId))
                .andExpect(jsonPath("$.summary", containsString("近 24 小时命中 1 次")))
                .andExpect(jsonPath("$.summary", containsString("#" + lowId + "「低优先级兜底」")))
                .andReturn();
        JsonNode fallbackBody = JSON.readTree(fallbackImpact.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(fallbackBody.get("warnings").toString())
                .contains("同接口有 1 条更高优先级生效规则先于它匹配")
                .contains("#" + caseRuleId + "「支付失败 Case」");

        // 3) 低优先级规则：无命中无场景，但同接口有竞争规则 → MEDIUM；后面没有规则可接管
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), lowId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskLevel").value("MEDIUM"))
                .andExpect(jsonPath("$.riskLabel").value("有一定影响"))
                .andExpect(jsonPath("$.active").value(true))
                .andExpect(jsonPath("$.traffic.hits").value(0))
                .andExpect(jsonPath("$.nextActive").doesNotExist())
                .andExpect(jsonPath("$.summary", containsString("近 24 小时没有命中，也没有场景引用")))
                .andExpect(jsonPath("$.summary", containsString("同接口没有后续生效规则可接管")))
                .andExpect(jsonPath("$.warnings[0]", containsString("近 24 小时没有命中记录")))
                .andExpect(jsonPath("$.warnings[1]", containsString("同接口有 2 条更高优先级生效规则先于它匹配")));

        // 4) 停用的高优先级规则：未生效 → NONE，不影响线上
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), disabledHighId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false))
                .andExpect(jsonPath("$.riskLevel").value("NONE"))
                .andExpect(jsonPath("$.riskLabel").value("无流量影响"))
                .andExpect(jsonPath("$.summary", containsString("当前未生效")))
                .andExpect(jsonPath("$.warnings[0]", containsString("规则已停用")));

        // 5) 独立接口：无竞争规则、无命中、无场景 → LOW，并明确说明同环境没有同接口规则
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), otherPathId)
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.riskLevel").value("LOW"))
                .andExpect(jsonPath("$.riskLabel").value("影响较低"))
                .andExpect(jsonPath("$.competitors", hasSize(0)))
                .andExpect(jsonPath("$.warnings", hasItem(containsString("同环境没有其他同 method/path/targetHost 的规则"))));

        // 6) 时间窗口参数：合法窗口回显；越界/非法 400
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), caseRuleId)
                        .param("hours", "1").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.traffic.windowHours").value(1));
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), caseRuleId)
                        .param("hours", "0").header("Host", "localhost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("1 到 168")));
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), caseRuleId)
                        .param("hours", "169").header("Host", "localhost"))
                .andExpect(status().isBadRequest());

        // 7) 未知规则 / 跨项目规则 404
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", f.project().getId(), 999999L)
                        .header("Host", "localhost"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message", containsString("不存在或不属于该项目")));
        Fixture other = fixture("IMPACTO");
        mockMvc.perform(get("/api/projects/{id}/http-rules/{ruleId}/impact", other.project().getId(), caseRuleId)
                        .header("Host", "localhost"))
                .andExpect(status().isNotFound());

        // 8) 只读：查询影响范围不写任何调用日志
        assertThat(logRepository.countByProjectId(f.project().getId())).isEqualTo(logsBefore);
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

    private long createScenario(Fixture f, String name, long ruleId) throws Exception {
        String body = "{\"environmentId\":" + f.env().getId() + ",\"name\":\"" + name
                + "\",\"items\":[{\"ruleId\":" + ruleId + "}]}";
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").contentType("application/json").content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    private void activateScenario(Fixture f, long scenarioId) throws Exception {
        mockMvc.perform(put("/api/projects/{id}/scenarios/active", f.project().getId())
                        .param("environment", "dev")
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"scenarioId\":" + scenarioId + "}"))
                .andExpect(status().isOk());
    }
}
