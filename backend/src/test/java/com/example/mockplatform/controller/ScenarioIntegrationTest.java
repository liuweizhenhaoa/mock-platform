package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MockScenario;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MockScenarioRepository;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 场景化 Case 组合（backlog #2 / R21）：CRUD 校验、按环境激活/停用、无头请求的场景注入与
 * 显式头优先、成员失效后的自然回落、config 下发的增量 scenario 块、生产环境拒绝启用。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:scenarios;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class ScenarioIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private MockScenarioRepository scenarioRepository;

    @Test
    void createsValidatesMembersAndLists() throws Exception {
        Fixture f = fixture("SCEN");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long slow = caseRule(f, "/api/sc", "slow", 11, "{\"tier\":\"slow\"}");

        // 兜底规则不是 Case：必须被拒
        mockMvc.perform(createReq(f.project(), f.dev(), "{\"name\":\"bad\",\"items\":[{\"ruleId\":"
                + f.fallbackId + "}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不是可切换的 Case")));
        // 空成员、重名、同接口两个 Case 同样被拒
        mockMvc.perform(createReq(f.project(), f.dev(), "{\"name\":\"空场景\",\"items\":[]}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(createReq(f.project(), f.dev(), scenarioJson("歧义", List.of(fast, slow))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只能选一个 Case")));
        long payQuick = caseRule(f, "/api/pay", "quick", 10, "{\"tier\":\"quick\"}");
        mockMvc.perform(createReq(f.project(), f.dev(), dupName(f, fast, payQuick)))
                .andExpect(status().isCreated());
        mockMvc.perform(createReq(f.project(), f.dev(), dupName(f, fast, payQuick)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("同名")));

        MvcResult list = mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode rows = JSON.readTree(list.getResponse().getContentAsByteArray());
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("active").asBoolean()).isFalse();
        JsonNode items = rows.get(0).get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("caseName").asText()).isEqualTo("fast");
        assertThat(items.get(0).get("method").asText()).isEqualTo("GET");
        assertThat(items.get(0).get("enabled").asBoolean()).isTrue();
    }

    @Test
    void activationSwitchesDefaultAnswerWithoutHeaders() throws Exception {
        Fixture f = fixture("SCACT");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long slow = caseRule(f, "/api/sc", "slow", 11, "{\"tier\":\"slow\"}");
        long payQuick = caseRule(f, "/api/pay", "quick", 10, "{\"tier\":\"quick\"}");
        long scenario = create(f.project(), f.dev(), scenarioJson("支付联调", List.of(fast, payQuick)));

        // 未激活：无头命中兜底
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"));
        activate(f, scenario, "dev");
        // 激活后：列表行的 active 必须翻成 true（生效判定按场景 id，不是环境 id）
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].active").value(true));
        // 激活后：无头走场景里该接口的 Case；场景没配的接口不受影响
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-Mock-Case", "fast"));
        // 显式头永远优先
        hit(f, "/api/sc", "slow").andExpect(jsonPath("$.tier").value("slow"));
        // 停用回到兜底
        activate(f, null, "dev");
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"));
        // 场景未覆盖的请求头值语义：未知 Case 名照旧回落
        activate(f, scenario, "dev");
        hit(f, "/api/sc", "no-such-case").andExpect(jsonPath("$.tier").value("base"));
    }

    @Test
    void inactiveMembersFallBackGracefullyAndDeleteClearsActivation() throws Exception {
        Fixture f = fixture("SCDEL");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long scenario = create(f.project(), f.dev(), scenarioJson("删我", List.of(fast)));
        activate(f, scenario, "dev");
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"));

        // 成员规则被停用：注入不会发生（候选集里没有它），自然回落兜底而不是 404
        mockMvc.perform(put("/api/http-rules/{id}", fast)
                        .header("Host", "localhost")
                        .contentType("application/json")
                        .content("{\"name\":\"case-fast\",\"path\":\"/api/sc\",\"method\":\"GET\","
                                + "\"statusCode\":200,\"contentType\":\"application/json\","
                                + "\"responseBody\":\"{\\\"tier\\\":\\\"fast\\\"}\","
                                + "\"matchHeaders\":{\"X-Mock-Case\":\"fast\"},\"priority\":10,"
                                + "\"enabled\":false,\"environmentId\":" + f.dev().getId()
                                + ",\"permanent\":true}"))
                .andExpect(status().isOk());
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"));

        mockMvc.perform(delete("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(jsonPath("$").isArray())
                .andExpect(jsonPath("$").isEmpty());
        // 环境引用已被清除（再查配置无 scenario 块）
        config(f).andExpect(jsonPath("$.scenario").doesNotExist());
    }

    @Test
    void configPayloadCarriesActiveScenario() throws Exception {
        Fixture f = fixture("SCCFG");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        config(f).andExpect(jsonPath("$.scenario").doesNotExist());
        long scenario = create(f.project(), f.dev(), scenarioJson("下发验证", List.of(fast)));
        activate(f, scenario, "dev");
        config(f).andExpect(jsonPath("$.scenario.name").value("下发验证"))
                .andExpect(jsonPath("$.scenario.items[0].case").value("fast"))
                .andExpect(jsonPath("$.scenario.items[0].method").value("GET"))
                .andExpect(jsonPath("$.scenario.items[0].ruleId").value(fast));
    }

    @Test
    void productionRejectsNewRulesAndActivationButAllowsDeactivation() throws Exception {
        Fixture f = fixture("SCPROD");
        Environment prod = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("prod", "prod env", null, true));

        // 平台口径：生产环境连停用态的新规则都拒绝，因此生产成员只可能是存量数据；
        // 生产链路用直接入库的场景行来验证激活闸门。
        mockMvc.perform(post("/api/projects/{id}/http-rules", f.project().getId())
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"prod-case\",\"path\":\"/api/sc\",\"method\":\"GET\","
                                + "\"statusCode\":200,\"contentType\":\"application/json\","
                                + "\"responseBody\":\"{}\",\"matchHeaders\":{\"X-Mock-Case\":\"fast\"},"
                                + "\"priority\":30,\"enabled\":false,\"environmentId\":" + prod.getId() + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("生产")));

        MockScenario seeded = new MockScenario();
        seeded.setProjectId(f.project().getId());
        seeded.setEnvironmentId(prod.getId());
        seeded.setName("生产演练");
        seeded.setItemsJson("[]");
        scenarioRepository.save(seeded);

        mockMvc.perform(put("/api/projects/{id}/scenarios/active", f.project().getId())
                        .header("Host", "localhost").param("environment", "prod")
                        .contentType("application/json")
                        .content("{\"scenarioId\":" + seeded.getId() + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("生产")));
        // 停用动作任何环境都允许
        mockMvc.perform(put("/api/projects/{id}/scenarios/active", f.project().getId())
                        .header("Host", "localhost").param("environment", "prod")
                        .contentType("application/json")
                        .content("{\"scenarioId\":null}"))
                .andExpect(status().isOk());
        // 生产环境里删除场景同样正常
        mockMvc.perform(delete("/api/projects/{id}/scenarios/{sid}", f.project().getId(), seeded.getId())
                        .header("Host", "localhost"))
                .andExpect(status().isOk());
    }

    @Test
    void foreignRulesAndCrossProjectAccessRejected() throws Exception {
        Fixture a = fixture("SCXA");
        Fixture b = fixture("SCXB");
        long foreignCase = caseRule(b, "/api/sc", "other", 10, "{\"tier\":\"other\"}");
        mockMvc.perform(createReq(a.project(), a.dev(), scenarioJson("越权", List.of(foreignCase))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不属于该环境")));
        long mine = caseRule(a, "/api/sc", "mine", 10, "{\"tier\":\"mine\"}");
        long scenario = create(a.project(), a.dev(), scenarioJson("仅本项目", List.of(mine)));
        mockMvc.perform(get("/api/projects/{id}/scenarios", b.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isEmpty());
        mockMvc.perform(delete("/api/projects/{id}/scenarios/{sid}", b.project().getId(), scenario)
                        .header("Host", "localhost"))
                .andExpect(status().isNotFound());
    }

    @Test
    void scenarioVariablesRenderBodyHeadersAndEvidence() throws Exception {
        Fixture f = fixture("SCVAR");
        long fast = rule(f.project(), f.dev(), "{\"name\":\"case-fast\",\"path\":\"/api/sc\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"fast\\\",\\\"orderId\\\":\\\"{{var.orderId}}\\\","
                + "\\\"bare\\\":\\\"{{orderId}}\\\",\\\"missing\\\":\\\"{{var.nope}}\\\"}\","
                + "\"responseHeaders\":{\"Location\":[\"/orders/{{var.orderId}}\"]},"
                + "\"matchHeaders\":{\"X-Mock-Case\":\"fast\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");

        // 未启用场景：变量上下文不存在，占位符保持字面（显式头命中同口径）
        hit(f, "/api/sc", "fast")
                .andExpect(jsonPath("$.orderId").value("{{var.orderId}}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Location", "/orders/{{var.orderId}}"));
        // 未启用场景时也不得出现场景回显头
        hit(f, "/api/sc", "fast")
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().doesNotExist("X-Mock-Scenario-Active"));

        long scenario = create(f.project(), f.dev(),
                "{\"name\":\"变量场景\",\"items\":[{\"ruleId\":" + fast + "}],"
                        + "\"variables\":{\"orderId\":\"O-777\"}}");
        activate(f, scenario, "dev");

        // 无头命中：var. 前缀与裸名都渲染；未知变量保持字面；回显头给出场景 id 与变量名清单
        hit(f, "/api/sc")
                .andExpect(jsonPath("$.orderId").value("O-777"))
                .andExpect(jsonPath("$.bare").value("O-777"))
                .andExpect(jsonPath("$.missing").value("{{var.nope}}"))
                .andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("Location", "/orders/O-777"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-Mock-Scenario-Active", String.valueOf(scenario)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().string("X-Mock-Scenario-Vars", "orderId"));

        // 显式 Case 头只豁免「注入」，不豁免「变量」：场景生效期间命中同一规则仍渲染
        hit(f, "/api/sc", "fast").andExpect(jsonPath("$.orderId").value("O-777"));

        // config 的 scenario 块随场景下发变量
        config(f).andExpect(jsonPath("$.scenario.variables.orderId").value("O-777"));

        // 停用后回到「无变量上下文」：字面保留、无回显头
        activate(f, null, "dev");
        hit(f, "/api/sc", "fast")
                .andExpect(jsonPath("$.orderId").value("{{var.orderId}}"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .header().doesNotExist("X-Mock-Scenario-Active"));
    }

    @Test
    void variableValidationRejectsBadNamesAndNonStringValues() throws Exception {
        Fixture f = fixture("SCVVAL");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"坏变量名\",\"items\":[{\"ruleId\":" + fast + "}],"
                                + "\"variables\":{\"9bad name!\":\"x\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("变量名")));
        // 结构化值（未来的响应抽取形态）本轮明确拒绝，避免歧义语义
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"结构化变量\",\"items\":[{\"ruleId\":" + fast + "}],"
                                + "\"variables\":{\"orderId\":{\"from\":\"rule:1\"}}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只支持字符串")));
    }

    // ------------------------------------------------------------------ helpers

    /** 兜底 + 一个额外接口（验证注入只影响成员接口）；返回 id 便于断言。 */
    private record Fixture(Project project, Environment dev, long fallbackId) {
    }

    private Fixture fixture(String prefix) throws Exception {
        Project project = project(prefix);
        Environment dev = environment(project, "dev");
        long fallback = rule(project, dev, "{\"name\":\"兜底\",\"path\":\"/api/sc\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"base\\\"}\",\"priority\":0,\"enabled\":true,"
                + "\"environmentId\":" + dev.getId() + ",\"permanent\":true}");
        return new Fixture(project, dev, fallback);
    }

    private long caseRule(Fixture f, String path, String caseName, int priority, String body)
            throws Exception {
        return rule(f.project(), f.dev(), "{\"name\":\"case-" + caseName + "\",\"path\":\"" + path + "\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":" + JSON.writeValueAsString(body) + ","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"" + caseName + "\"},"
                + "\"priority\":" + priority + ",\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
    }

    private long rule(Project project, Environment env, String payload) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", project.getId())
                        .header("Host", "localhost")
                        .contentType("application/json")
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    private String dupName(Fixture f, long first, long second) {
        return scenarioJson("支付联调", List.of(first, second));
    }

    private String scenarioJson(String name, List<Long> ruleIds) {
        List<String> items = new ArrayList<>();
        for (Long id : ruleIds) {
            items.add("{\"ruleId\":" + id + "}");
        }
        return "{\"name\":\"" + name + "\",\"items\":[" + String.join(",", items) + "]}";
    }

    private org.springframework.test.web.servlet.RequestBuilder createReq(Project project,
                                                                       Environment env, String body) {
        return post("/api/projects/{id}/scenarios", project.getId())
                .header("Host", "localhost").contentType("application/json")
                .content(body.replace("\"items\"", "\"environmentId\":" + env.getId() + ",\"items\""));
    }

    private long create(Project project, Environment env, String body) throws Exception {
        MvcResult result = mockMvc.perform(createReq(project, env, body))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    private void activate(Fixture f, Long scenarioId, String envCode) throws Exception {
        mockMvc.perform(put("/api/projects/{id}/scenarios/active", f.project().getId())
                        .header("Host", "localhost").param("environment", envCode)
                        .contentType("application/json")
                        .content(scenarioId == null ? "{\"scenarioId\":null}"
                                : "{\"scenarioId\":" + scenarioId + "}"))
                .andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions hit(Fixture f, String path)
            throws Exception {
        return mockMvc.perform(get("/mock/" + f.project().getCode() + path)
                .header("Host", "localhost").header("X-Mock-Env", "dev"));
    }

    private org.springframework.test.web.servlet.ResultActions hit(Fixture f, String path, String caseHeader)
            throws Exception {
        return mockMvc.perform(get("/mock/" + f.project().getCode() + path)
                .header("Host", "localhost").header("X-Mock-Env", "dev")
                .header("X-Mock-Case", caseHeader));
    }

    private org.springframework.test.web.servlet.ResultActions config(Fixture f) throws Exception {
        return mockMvc.perform(get("/api/mock-client/config")
                .header("Host", "localhost")
                .param("projectCode", f.project().getCode())
                .param("envCode", "dev"));
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private Environment environment(Project project, String code) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, false));
    }
}
