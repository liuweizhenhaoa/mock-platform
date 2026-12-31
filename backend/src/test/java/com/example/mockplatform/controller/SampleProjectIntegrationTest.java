package com.example.mockplatform.controller;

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
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 示例项目（R34）：一键创建电商下单链路示例——9 条规则（动态模板、多 Case 与兜底、通配、延迟）、
 * 1 个场景；规则真实命中、默认无重复、二次创建生成不冲突的新编码。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:sampleproject;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class SampleProjectIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Test
    void createsWorkingSampleProject() throws Exception {
        MvcResult created = mockMvc.perform(post("/api/projects/sample").header("Host", "localhost"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.project.code").value(startsWith("sample-shop")))
                .andExpect(jsonPath("$.project.name").value("示例项目：电商下单链路"))
                .andExpect(jsonPath("$.environment.code").value("default"))
                .andExpect(jsonPath("$.counts.rules").value(9))
                .andExpect(jsonPath("$.counts.caseRules").value(2))
                .andExpect(jsonPath("$.counts.scenarios").value(1))
                .andExpect(jsonPath("$.rules", hasSize(9)))
                .andExpect(jsonPath("$.scenario.name").value("下单支付成功"))
                .andExpect(jsonPath("$.scenario.active").value(false))
                .andExpect(jsonPath("$.entry.envHeader").value("X-Mock-Env: default"))
                .andExpect(jsonPath("$.nextSteps", hasSize(5)))
                .andReturn();
        JsonNode body = JSON.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8));
        String code = body.get("project").get("code").asText();
        long projectId = body.get("project").get("id").asLong();
        long envId = body.get("environment").get("id").asLong();
        assertThat(code).startsWith("sample-shop");
        assertThat(body.get("rules").get(4).get("highlight").asText()).contains("X-Mock-Case: success");
        assertThat(body.get("rules").get(0).get("highlight").asText()).contains("random.uuid");

        // 规则列表：9 条，支付三条按优先级 10/9/1 排列，通配与延迟都在
        MvcResult rulesResult = mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "default").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(9)))
                .andReturn();
        JsonNode rules = JSON.readTree(rulesResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        int payCount = 0;
        int[] payPriorities = new int[3];
        boolean hasWildcard = false;
        boolean hasDelay = false;
        boolean hasPathVar = false;
        for (JsonNode rule : rules) {
            String path = rule.get("path").asText();
            if ("/api/pay".equals(path)) {
                payPriorities[payCount++] = rule.get("priority").asInt();
            }
            if ("/api/recommend/**".equals(path)) {
                hasWildcard = true;
            }
            if ("/api/coupons".equals(path)) {
                hasDelay = rule.get("delayMs").asInt() == 300;
            }
            if ("/api/orders/{orderId}".equals(path)) {
                hasPathVar = true;
            }
        }
        assertThat(payCount).isEqualTo(3);
        assertThat(payPriorities).containsExactly(10, 9, 1);
        assertThat(hasWildcard).isTrue();
        assertThat(hasDelay).isTrue();
        assertThat(hasPathVar).isTrue();

        // 场景：1 个未启用的「下单支付成功」
        mockMvc.perform(get("/api/projects/{id}/scenarios", projectId)
                        .param("environment", "default").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].name").value("下单支付成功"))
                .andExpect(jsonPath("$[0].active").value(false))
                .andExpect(jsonPath("$[0].items[0].path").value("/api/pay"))
                .andExpect(jsonPath("$[0].items[0].caseName").value("success"));

        // 真实命中：动态模板渲染、商品列表、支付三种结果、通配路径、延迟规则
        String loginBody = mockMvc.perform(post("/mock/{code}/api/auth/login", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode login = JSON.readTree(loginBody);
        assertThat(login.get("code").asInt()).isZero();
        String token = login.get("data").get("token").asText();
        assertThat(token).doesNotContain("{{").isNotBlank();
        assertThat(login.get("data").get("expiresAt").asText()).doesNotContain("{{now}}");

        mockMvc.perform(get("/mock/{code}/api/products", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].name").value("机械键盘"));

        mockMvc.perform(post("/mock/{code}/api/pay", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default")
                        .header("X-Mock-Case", "success").contentType("application/json").content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus").value("SUCCESS"));
        mockMvc.perform(post("/mock/{code}/api/pay", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default")
                        .header("X-Mock-Case", "declined").contentType("application/json").content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1001))
                .andExpect(jsonPath("$.message").value("银行卡余额不足"));
        mockMvc.perform(post("/mock/{code}/api/pay", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.payStatus").value("PENDING"));

        mockMvc.perform(get("/mock/{code}/api/recommend/books", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].sku").value("P-1001"));
        mockMvc.perform(get("/mock/{code}/api/coupons", code)
                        .header("Host", "localhost").header("X-Mock-Env", "default"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 示例规则默认没有重复 / 遮蔽 / 同响应问题
        mockMvc.perform(get("/api/projects/{id}/http-rules/duplicates", projectId)
                        .param("environment", "default").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.rules").value(9))
                .andExpect(jsonPath("$.summary.findings").value(0))
                .andExpect(jsonPath("$.summary.clean").value(true));

        // 二次创建：生成不冲突的新编码，不修改第一个示例项目
        mockMvc.perform(post("/api/projects/sample").header("Host", "localhost"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.project.code").value(startsWith("sample-shop")))
                .andExpect(jsonPath("$.environment.id").value(greaterThanOrEqualTo(1)));
        MvcResult second = mockMvc.perform(post("/api/projects/sample").header("Host", "localhost"))
                .andExpect(status().isCreated()).andReturn();
        String thirdCode = JSON.readTree(second.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("project").get("code").asText();
        assertThat(thirdCode).startsWith("sample-shop").isNotEqualTo(code);
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "default").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(9)));
        assertThat(envId).isPositive();
    }
}
