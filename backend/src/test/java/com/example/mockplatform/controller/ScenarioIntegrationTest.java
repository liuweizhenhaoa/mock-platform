package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.MockScenario;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MockScenarioRepository;
import com.example.mockplatform.service.LogService;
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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 场景化 Case 组合（backlog #2 / R21）：CRUD 校验、按环境激活/停用、无头请求的场景注入与
 * 显式头优先、成员失效后的自然回落、config 下发的增量 scenario 块、生产环境拒绝启用。
 * R22 加入场景变量渲染；R23 加入「前一步命中响应 → 抽取字段 → 后一步模板渲染」的动态联动。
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
    @Autowired
    private LogService logService;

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
        // 静态变量的值形态仍只接受字符串；跨接口联动走成员的「响应字段抽取」配置（R23）
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"结构化变量\",\"items\":[{\"ruleId\":" + fast + "}],"
                                + "\"variables\":{\"orderId\":{\"from\":\"rule:1\"}}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只支持字符串")));
    }

    // ------------------------------------------------------------------ R23 响应字段抽取

    @Test
    void extractedValueFlowsFromSourceStepToConsumerStep() throws Exception {
        Fixture f = fixture("SCEXTR");
        // 成员 A（来源步）：响应里带嵌套标量，配两条抽取
        long fast = rule(f.project(), f.dev(), "{\"name\":\"case-fast\",\"path\":\"/api/sc\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"fast\\\","
                + "\\\"data\\\":{\\\"orderId\\\":\\\"O-2026\\\"},"
                + "\\\"items\\\":[{\\\"sku\\\":\\\"S-9\\\"}]}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"fast\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        // 成员 B（消费步）：{{var.x}} 与裸名都会读到动态值
        long quick = rule(f.project(), f.dev(), "{\"name\":\"case-quick\",\"path\":\"/api/pay\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"paid\\\":\\\"{{var.orderId}}\\\",\\\"sku\\\":\\\"{{sku}}\\\"}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"quick\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        long scenario = create(f.project(), f.dev(),
                "{\"name\":\"抽取联动\",\"items\":["
                        + "{\"ruleId\":" + fast + ",\"extract\":["
                        + "{\"var\":\"orderId\",\"from\":\"data.orderId\"},"
                        + "{\"var\":\"sku\",\"from\":\"items[0].sku\"}]},"
                        + "{\"ruleId\":" + quick + "}],"
                        + "\"variables\":{\"orderId\":\"STATIC\"}}");

        // 抽取配置随场景持久化，view 原样回读
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].items[0].extract[0].var").value("orderId"))
                .andExpect(jsonPath("$[0].items[0].extract[0].from").value("data.orderId"))
                .andExpect(jsonPath("$[0].items[0].extract[1].from").value("items[0].sku"))
                .andExpect(jsonPath("$[0].items[1].extract").isEmpty());

        // 未启用场景：抽取配置完全不生效（无上下文、无回显头）
        hit(f, "/api/sc", "fast")
                .andExpect(header().doesNotExist("X-Mock-Scenario-Extract"));

        activate(f, scenario, "dev");
        // 启用后、来源步命中前：消费步只能看到静态值；未定义变量保持字面
        hit(f, "/api/pay").andExpect(jsonPath("$.paid").value("STATIC"))
                .andExpect(jsonPath("$.sku").value("{{sku}}"));

        // 命中来源步（无头 → 注入 fast）：回显头声明两条抽取都成功
        hit(f, "/api/sc")
                .andExpect(header().string("X-Mock-Scenario-Extract", "orderId=ok,sku=ok"))
                .andExpect(header().string("X-Mock-Scenario-Active", String.valueOf(scenario)));

        // 后续步：动态值覆盖同名静态值，裸名同样生效；变量名清单并入 sku
        hit(f, "/api/pay")
                .andExpect(jsonPath("$.paid").value("O-2026"))
                .andExpect(jsonPath("$.sku").value("S-9"))
                .andExpect(header().string("X-Mock-Scenario-Vars", "orderId,sku"));

        // config 下发的是「当前生效值」：动态覆盖静态
        config(f).andExpect(jsonPath("$.scenario.variables.orderId").value("O-2026"))
                .andExpect(jsonPath("$.scenario.variables.sku").value("S-9"));

        // 重新启用即清空（内存联动状态从干净开始）；显式 Case 头不豁免抽取
        activate(f, scenario, "dev");
        hit(f, "/api/pay").andExpect(jsonPath("$.paid").value("STATIC"));
        hit(f, "/api/sc", "fast")
                .andExpect(header().string("X-Mock-Scenario-Extract", "orderId=ok,sku=ok"));
        hit(f, "/api/pay").andExpect(jsonPath("$.paid").value("O-2026"));

        // 停用场景：动态与静态一起消失，回到「无变量上下文」
        activate(f, null, "dev");
        hit(f, "/api/pay", "quick").andExpect(jsonPath("$.paid").value("{{var.orderId}}"));
    }

    @Test
    void extractionFailuresKeepOldValueAndLogEvidence() throws Exception {
        Fixture f = fixture("SCEXFL");
        // 来源步 1：一条路径命中、一条断裂；断裂只记状态、不产生变量也不影响别的值
        long good = rule(f.project(), f.dev(), "{\"name\":\"case-good\",\"path\":\"/api/src1\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"data\\\":{\\\"orderId\\\":\\\"O-1\\\"}}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"good\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        // 来源步 2：与来源步 1 同名变量、路径断裂 → 失败保留旧值 O-1
        long broken = rule(f.project(), f.dev(), "{\"name\":\"case-broken\",\"path\":\"/api/src2\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"data\\\":{}}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"broken\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        // 来源步 3：响应不是 JSON → fail:not-json
        long raw = rule(f.project(), f.dev(), "{\"name\":\"case-raw\",\"path\":\"/api/src3\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"text/plain\","
                + "\"responseBody\":\"plain text\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"raw\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        // 消费步：读取 orderId
        long consumer = rule(f.project(), f.dev(), "{\"name\":\"case-use\",\"path\":\"/api/use\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"used\\\":\\\"{{var.orderId}}\\\"}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"use\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"失败语义\",\"items\":["
                                + "{\"ruleId\":" + good + ",\"extract\":["
                                + "{\"var\":\"orderId\",\"from\":\"data.orderId\"},"
                                + "{\"var\":\"ghost\",\"from\":\"data.nope\"}]},"
                                + "{\"ruleId\":" + broken + ",\"extract\":["
                                + "{\"var\":\"orderId\",\"from\":\"data.orderId\"}]},"
                                + "{\"ruleId\":" + raw + ",\"extract\":["
                                + "{\"var\":\"orderId\",\"from\":\"data.orderId\"}]},"
                                + "{\"ruleId\":" + consumer + "}]}"))
                .andExpect(status().isCreated());
        JsonNode rows = JSON.readTree(mockMvc.perform(get("/api/projects/{id}/scenarios",
                        f.project().getId()).header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
        long scenario = rows.get(0).get("id").asLong();
        activate(f, scenario, "dev");

        // 来源步 1：orderId=ok、ghost=fail:not-found（升序回显）
        hit(f, "/api/src1").andExpect(header().string("X-Mock-Scenario-Extract",
                "ghost=fail:not-found,orderId=ok"));
        // 来源步 2：路径断裂 → 旧值 O-1 保留，消费步照常渲染
        hit(f, "/api/src2").andExpect(header().string("X-Mock-Scenario-Extract", "orderId=fail:not-found"));
        hit(f, "/api/use").andExpect(jsonPath("$.used").value("O-1"));
        // 来源步 3：非 JSON → 依旧不动旧值
        hit(f, "/api/src3").andExpect(header().string("X-Mock-Scenario-Extract", "orderId=fail:not-json"));
        hit(f, "/api/use").andExpect(jsonPath("$.used").value("O-1"));

        // 日志证据：来源步记录 extractions 明细（按规则过滤，避免并发写入干扰；稍等落库提交）。
        Thread.sleep(150);
        JsonNode rawDiag = JSON.readTree(hitLogFor(f, raw).getDiagnostics());
        assertThat(rawDiag.at("/scenario/extractions/0/var").asText()).isEqualTo("orderId");
        assertThat(rawDiag.at("/scenario/extractions/0/status").asText()).isEqualTo("fail:not-json");
        assertThat(rawDiag.at("/scenario/extractions/0/from").asText()).isEqualTo("data.orderId");
        // 再命中带多条抽取的来源步：extractions 两行、顺序按配置（orderId、ghost）
        hit(f, "/api/src1");
        Thread.sleep(150);
        JsonNode srcDiag = JSON.readTree(hitLogFor(f, good).getDiagnostics());
        assertThat(srcDiag.at("/scenario/extractions/0/var").asText()).isEqualTo("orderId");
        assertThat(srcDiag.at("/scenario/extractions/0/status").asText()).isEqualTo("ok");
        assertThat(srcDiag.at("/scenario/extractions/1/var").asText()).isEqualTo("ghost");
        assertThat(srcDiag.at("/scenario/extractions/1/status").asText()).isEqualTo("fail:not-found");
        // 消费步日志：extractedNames 说明 orderId 此刻来自抽取；variables 里是合并后的生效值
        hit(f, "/api/use");
        Thread.sleep(150);
        JsonNode useDiag = JSON.readTree(hitLogFor(f, consumer).getDiagnostics());
        assertThat(useDiag.path("scenario").path("extractedNames").asText()).isEqualTo("orderId");
        assertThat(useDiag.at("/scenario/variables/orderId").asText()).isEqualTo("O-1");
    }

    @Test
    void extractionConfigValidationRejectsIllegalRules() throws Exception {
        Fixture f = fixture("SCEXVAL");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");

        // 路径不合法（通配/表达式一概拒绝）
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"坏路径\",\"items\":[{\"ruleId\":" + fast
                                + ",\"extract\":[{\"var\":\"v\",\"from\":\"data[*].id\"}]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("抽取路径")));
        // 变量名口径与静态变量一致
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"坏变量\",\"items\":[{\"ruleId\":" + fast
                                + ",\"extract\":[{\"var\":\"9bad!\",\"from\":\"a.b\"}]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("变量名")));
        // 同成员内变量名重复
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"重复变量\",\"items\":[{\"ruleId\":" + fast + ",\"extract\":["
                                + "{\"var\":\"v\",\"from\":\"a\"},{\"var\":\"v\",\"from\":\"b\"}]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("重复")));
        // 单成员超过 10 条
        String eleven = IntStream.rangeClosed(1, 11)
                .mapToObj(i -> "{\"var\":\"v" + i + "\",\"from\":\"a" + i + "\"}")
                .collect(Collectors.joining(","));
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"超条数\",\"items\":[{\"ruleId\":" + fast
                                + ",\"extract\":[" + eleven + "]}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("单个成员")));
        // 全场景超过 50 个：6 个成员各 10 条（成员间同名变量是合法的，超限点在总量）
        List<String> members = new ArrayList<>();
        for (int m = 0; m < 6; m++) {
            final int member = m;
            long ruleId = caseRule(f, "/api/ex" + m, "c" + m, 10, "{\"tier\":\"x\"}");
            String rowsJson = IntStream.rangeClosed(1, 10)
                    .mapToObj(i -> "{\"var\":\"w" + member + i + "\",\"from\":\"a.b\"}")
                    .collect(Collectors.joining(","));
            members.add("{\"ruleId\":" + ruleId + ",\"extract\":[" + rowsJson + "]}");
        }
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"超总量\",\"items\":[" + String.join(",", members) + "]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("全场景")));
        // 空行（两个字段都没填）容忍跳过，不算非法
        mockMvc.perform(createReq(f.project(), f.dev(),
                        "{\"name\":\"空行容忍\",\"items\":[{\"ruleId\":" + fast
                                + ",\"extract\":[{\"var\":\"\",\"from\":\"\"}]}]}"))
                .andExpect(status().isCreated());
    }

    // ------------------------------------------------------------------ helpers

    /** 兜底 + 一个额外接口（验证注入只影响成员接口）；返回 id 便于断言。 */
    // ------------------------------------------------------------------ R26 步骤编排

    @Test
    void orderedStepsEnforceSequenceLoopAndResetOnActivate() throws Exception {
        Fixture f = fixture("SCORD");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long payQuick = caseRule(f, "/api/pay", "quick", 10, "{\"tier\":\"quick\"}");
        long doneOk = caseRule(f, "/api/done", "ok", 10, "{\"tier\":\"done\"}");
        // 三个接口各自的兜底应答（未轮到/走完时回落这里，而不是 404）
        long payBase = rule(f.project(), f.dev(), "{\"name\":\"pay-base\",\"path\":\"/api/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"pay-base\\\"}\",\"priority\":0,"
                + "\"enabled\":true,\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        rule(f.project(), f.dev(), "{\"name\":\"done-base\",\"path\":\"/api/done\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"done-base\\\"}\",\"priority\":0,"
                + "\"enabled\":true,\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        long scenario = create(f.project(), f.dev(), "{\"name\":\"顺序循环\",\"items\":["
                + "{\"ruleId\":" + fast + "},{\"ruleId\":" + payQuick + "},{\"ruleId\":" + doneOk + "}],"
                + "\"orchestration\":{\"mode\":\"ordered\",\"loop\":true}}");

        // 编排配置回读
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].orchestration.mode").value("ordered"))
                .andExpect(jsonPath("$[0].orchestration.loop").value(true));

        activate(f, scenario, "dev");
        // 还没走第 1 步就请求第 2 步：不注入、回落兜底、回显 waiting 与期望步
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("pay-base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/3:waiting"))
                .andExpect(header().doesNotExist("X-Mock-Case"));
        // 第 1 步：注入 fast
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/3:injected"))
                .andExpect(header().string("X-Mock-Case", "fast"));
        // 重复第 1 步：已走过 → handed back to fallback
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/3:passed"));
        // 跳过第 2 步直接第 3 步：waiting
        hit(f, "/api/done").andExpect(jsonPath("$.tier").value("done-base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "3/3:waiting"));
        // 第 2、3 步按顺序命中
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/3:injected"));
        hit(f, "/api/done").andExpect(jsonPath("$.tier").value("done"))
                .andExpect(header().string("X-Mock-Scenario-Step", "3/3:injected"));
        // loop=true：最后一步后游标回到第 1 步，可以再走一轮
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/3:injected"));
        // 显式 X-Mock-Case 头优先，且不推进游标（此刻期望第 2 步 pay）
        hit(f, "/api/done", "ok").andExpect(jsonPath("$.tier").value("done"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/3:injected"));

        // 日志证据：waiting 的一次记录了步骤下标/总数/期望步/结果
        Thread.sleep(150);
        JsonNode payBaseLog = JSON.readTree(hitLogFor(f, payBase).getDiagnostics());
        assertThat(payBaseLog.at("/scenario/step/outcome").asText()).isEqualTo("waiting");
        assertThat(payBaseLog.at("/scenario/step/index").asInt()).isEqualTo(2);
        assertThat(payBaseLog.at("/scenario/step/total").asInt()).isEqualTo(3);
        assertThat(payBaseLog.at("/scenario/step/expected").asInt()).isEqualTo(1);
        assertThat(payBaseLog.at("/scenario/step/loop").asBoolean()).isTrue();
        assertThat(payBaseLog.path("scenario").path("injectedCase").isMissingNode()).isTrue();

        // 停用后再启用：游标清空，回到第 1 步一切从新开始
        activate(f, null, "dev");
        activate(f, scenario, "dev");
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("pay-base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/3:waiting"));
        // config 下发编排块与步骤序号
        config(f).andExpect(jsonPath("$.scenario.orchestration.mode").value("ordered"))
                .andExpect(jsonPath("$.scenario.orchestration.loop").value(true))
                .andExpect(jsonPath("$.scenario.items[0].step").value(1))
                .andExpect(jsonPath("$.scenario.items[2].step").value(3));
    }

    @Test
    void orderedWithoutLoopCompletesThenFallsBack() throws Exception {
        Fixture f = fixture("SCFIN");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long payQuick = caseRule(f, "/api/pay", "quick", 10, "{\"tier\":\"quick\"}");
        rule(f.project(), f.dev(), "{\"name\":\"pay-base\",\"path\":\"/api/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"pay-base\\\"}\",\"priority\":0,"
                + "\"enabled\":true,\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        long scenario = create(f.project(), f.dev(), "{\"name\":\"一次到底\",\"items\":["
                + "{\"ruleId\":" + fast + "},{\"ruleId\":" + payQuick + "}],"
                + "\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}");
        activate(f, scenario, "dev");
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:injected"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:injected"));
        // 走完且不循环：后续成员请求一律回落兜底，回显 done
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:done"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("pay-base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:done"));
        // 编辑场景保存会重置游标（顺序重排后不能沿用旧进度）
        mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"一次到底\",\"items\":[{\"ruleId\":" + payQuick
                                + "},{\"ruleId\":" + fast + "}],"
                                + "\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}"))
                .andExpect(status().isOk());
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:injected"));
    }

    @Test
    void memberConditionsGateInjectionOnMergedVariables() throws Exception {
        Fixture f = fixture("SCCND");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long payQuick = caseRule(f, "/api/pay", "quick", 10, "{\"tier\":\"quick\"}");
        rule(f.project(), f.dev(), "{\"name\":\"pay-base\",\"path\":\"/api/pay\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"tier\\\":\\\"pay-base\\\"}\",\"priority\":0,"
                + "\"enabled\":true,\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        // 自由模式 + 条件：只有 tier=vip 时才注入 fast，且 pay 仅在存在 orderId 时注入
        long scenario = create(f.project(), f.dev(), "{\"name\":\"带条件\",\"items\":["
                + "{\"ruleId\":" + fast + ",\"when\":{\"var\":\"tier\",\"op\":\"equals\",\"value\":\"gold\"}},"
                + "{\"ruleId\":" + payQuick + ",\"when\":{\"var\":\"orderId\",\"op\":\"exists\"}}],"
                + "\"variables\":{\"tier\":\"vip\",\"orderId\":\"O-9\"}}");
        // 条件随场景持久化回读
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(jsonPath("$[0].items[0].when.var").value("tier"))
                .andExpect(jsonPath("$[0].items[0].when.op").value("equals"))
                .andExpect(jsonPath("$[0].items[0].when.value").value("gold"))
                .andExpect(jsonPath("$[0].items[1].when.op").value("exists"))
                .andExpect(jsonPath("$[0].items[1].when.value").doesNotExist());

        activate(f, scenario, "dev");
        // 条件不满足：不注入、回落兜底，回显 condition-false
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:condition-false"))
                .andExpect(header().doesNotExist("X-Mock-Case"));
        // 条件满足（exists）：注入
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:injected"));

        // 改条件为 equals 且值匹配 → 注入；再改成不匹配的值 → 不注入
        mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"带条件\",\"items\":["
                                + "{\"ruleId\":" + fast
                                + ",\"when\":{\"var\":\"tier\",\"op\":\"equals\",\"value\":\"vip\"}},"
                                + "{\"ruleId\":" + payQuick
                                + ",\"when\":{\"var\":\"tier\",\"op\":\"notEquals\",\"value\":\"vip\"}}],"
                                + "\"variables\":{\"tier\":\"vip\"}}"))
                .andExpect(status().isOk());
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("fast"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:injected"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("pay-base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:condition-false"));
        // notExists：变量不存在时为真（这里 orderId 未定义）
        mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"带条件\",\"items\":["
                                + "{\"ruleId\":" + fast
                                + ",\"when\":{\"var\":\"tier\",\"op\":\"notExists\"}},"
                                + "{\"ruleId\":" + payQuick
                                + ",\"when\":{\"var\":\"orderId\",\"op\":\"notExists\"}}],"
                                + "\"variables\":{\"tier\":\"vip\"}}"))
                .andExpect(status().isOk());
        hit(f, "/api/sc").andExpect(jsonPath("$.tier").value("base"))
                .andExpect(header().string("X-Mock-Scenario-Step", "1/2:condition-false"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:injected"));

        // 条件可以用「前一步抽取」出来的动态变量：有序 + 第 2 步 when orderId == O-77
        long src = rule(f.project(), f.dev(), "{\"name\":\"src\",\"path\":\"/api/src\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"orderId\\\":\\\"O-77\\\"}\","
                + "\"matchHeaders\":{\"X-Mock-Case\":\"src\"},\"priority\":10,\"enabled\":true,"
                + "\"environmentId\":" + f.dev().getId() + ",\"permanent\":true}");
        long chained = create(f.project(), f.dev(), "{\"name\":\"抽取条件联动\",\"items\":["
                + "{\"ruleId\":" + src + ",\"extract\":[{\"var\":\"orderId\",\"from\":\"orderId\"}]},"
                + "{\"ruleId\":" + payQuick
                + ",\"when\":{\"var\":\"orderId\",\"op\":\"equals\",\"value\":\"O-77\"}}],"
                + "\"orchestration\":{\"mode\":\"ordered\",\"loop\":false}}");
        activate(f, chained, "dev");
        hit(f, "/api/src").andExpect(header().string("X-Mock-Scenario-Step", "1/2:injected"));
        hit(f, "/api/pay").andExpect(jsonPath("$.tier").value("quick"))
                .andExpect(header().string("X-Mock-Scenario-Step", "2/2:injected"))
                .andExpect(header().string("X-Mock-Scenario-Vars", "orderId"));
    }

    @Test
    void orchestrationAndConditionValidationRejectsBadInput() throws Exception {
        Fixture f = fixture("SCVAL");
        long fast = caseRule(f, "/api/sc", "fast", 10, "{\"tier\":\"fast\"}");
        long scenario = create(f.project(), f.dev(), "{\"name\":\"默认自由\",\"items\":[{\"ruleId\":"
                + fast + "}]}");
        // 未配置编排：视图返回规范化默认 free / loop=false
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(jsonPath("$[0].orchestration.mode").value("free"))
                .andExpect(jsonPath("$[0].orchestration.loop").value(false));

        // 非法编排模式
        mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"默认自由\",\"items\":[{\"ruleId\":" + fast
                                + "}],\"orchestration\":{\"mode\":\"weird\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("步骤编排模式")));
        // free + loop 被拒
        mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"name\":\"默认自由\",\"items\":[{\"ruleId\":" + fast
                                + "}],\"orchestration\":{\"mode\":\"free\",\"loop\":true}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("循环")));
        // 条件非法：变量名 / 算子 / 缺值 / exists 带值
        String[][] bad = {
                {"{\"var\":\"1bad\",\"op\":\"exists\"}", "条件变量名"},
                {"{\"var\":\"tier\",\"op\":\"like\",\"value\":\"v\"}", "条件算子"},
                {"{\"var\":\"tier\",\"op\":\"equals\"}", "需要提供比较值"},
                {"{\"var\":\"tier\",\"op\":\"exists\",\"value\":\"x\"}", "不接受比较值"}
        };
        for (String[] row : bad) {
            mockMvc.perform(put("/api/projects/{id}/scenarios/{sid}", f.project().getId(), scenario)
                            .header("Host", "localhost").contentType("application/json")
                            .content("{\"name\":\"默认自由\",\"items\":[{\"ruleId\":" + fast
                                    + ",\"when\":" + row[0] + "}]}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString(row[1])));
        }
        // 失败请求不改动已存场景
        mockMvc.perform(get("/api/projects/{id}/scenarios", f.project().getId())
                        .header("Host", "localhost").param("environment", "dev"))
                .andExpect(jsonPath("$[0].name").value("默认自由"))
                .andExpect(jsonPath("$[0].orchestration.mode").value("free"));
    }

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

    /** 指定规则最近一条命中日志：按 ruleId 过滤读证据，不受其它写入干扰。 */
    private InvocationLog hitLogFor(Fixture f, long ruleId) {
        return logService.query(f.project().getId(), "HTTP", true, null, null, null,
                        ruleId, null, 0, 1)
                .getContent().get(0);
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
