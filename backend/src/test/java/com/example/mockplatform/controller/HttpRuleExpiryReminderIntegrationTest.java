package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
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
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.lessThan;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 规则责任人 + 过期提醒（R31）：责任人可设置/清除/裁剪空白、随更新保留、随克隆继承；
 * 过期提醒按「规则责任人 → 环境责任人 → 项目负责人」解析并分组，按到期时间升序，
 * 只列启用且带有效期的规则，窗口参数校验与只读。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:ruleexpiry;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleExpiryReminderIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private EnvironmentRepository environmentRepository;

    @Test
    void ownerLifecycleAndExpiryReminders() throws Exception {
        Project project = projectService.create(new ProjectRequest(
                "EXPR" + (System.nanoTime() % 100_000L), "expiry reminder test", null));
        Long projectId = project.getId();
        Environment dev = projectService.createEnvironment(projectId,
                new EnvironmentRequest("dev", "dev env", null, false));
        Environment ops = projectService.createEnvironment(projectId,
                new EnvironmentRequest("ops", "ops env", null, false));
        // 环境责任人：dev 由 env-lead 负责；ops 清空环境责任人，用于验证回退到项目负责人。
        dev.setOwner("env-lead");
        environmentRepository.save(dev);
        ops.setOwner(null);
        environmentRepository.save(ops);

        Instant now = Instant.now();
        long expiredId = createRule(projectId, dev.getId(), "已过期规则", "/expired", true,
                now.minus(2, ChronoUnit.HOURS));
        long soonId = createRule(projectId, dev.getId(), "三小时后过期", "/soon", true,
                now.plus(3, ChronoUnit.HOURS));
        long midId = createRule(projectId, dev.getId(), "五天后过期", "/mid", true,
                now.plus(5, ChronoUnit.DAYS));
        long farId = createRule(projectId, dev.getId(), "二十天后过期", "/far", true,
                now.plus(20, ChronoUnit.DAYS));
        long permanentId = createRule(projectId, dev.getId(), "永久规则", "/permanent", true, null);
        long disabledId = createRule(projectId, dev.getId(), "停用的将过期规则", "/disabled", false,
                now.plus(1, ChronoUnit.HOURS));
        long opsRuleId = createRule(projectId, ops.getId(), "环境责任人兜底", "/ops", true,
                now.plus(2, ChronoUnit.HOURS));

        // 1) 设置责任人：首尾空白裁剪
        mockMvc.perform(put("/api/http-rules/{id}/owner", soonId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"  alice  \"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(soonId))
                .andExpect(jsonPath("$.owner").value("alice"));
        mockMvc.perform(put("/api/http-rules/{id}/owner", farId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"bob\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("bob"));
        // 幂等：重复设置同一个人不报错、值不变
        mockMvc.perform(put("/api/http-rules/{id}/owner", soonId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"alice\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("alice"));

        // 2) 清除责任人：空白字符串归一化为 null，随后可再次设置
        MvcResult cleared = mockMvc.perform(put("/api/http-rules/{id}/owner", midId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"  \"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode clearedBody = JSON.readTree(cleared.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(clearedBody.get("owner") == null || clearedBody.get("owner").isNull()).isTrue();
        mockMvc.perform(put("/api/http-rules/{id}/owner", midId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"carol\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value("carol"));
        mockMvc.perform(put("/api/http-rules/{id}/owner", midId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").doesNotExist());

        // 3) 超长 / 未知规则
        String tooLong = "x".repeat(65);
        mockMvc.perform(put("/api/http-rules/{id}/owner", soonId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"" + tooLong + "\"}"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(put("/api/http-rules/{id}/owner", 999999L)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"alice\"}"))
                .andExpect(status().isNotFound());

        // 4) 普通更新保留责任人；克隆继承责任人
        mockMvc.perform(put("/api/http-rules/{id}", soonId)
                        .header("Host", "localhost").contentType("application/json")
                        .content(rulePayload(dev.getId(), "三小时后过期（改名）", "/soon", true,
                                now.plus(3, ChronoUnit.HOURS))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("三小时后过期（改名）"))
                .andExpect(jsonPath("$.owner").value("alice"));
        mockMvc.perform(post("/api/http-rules/{id}/clone", soonId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.owner").value("alice"))
                .andExpect(jsonPath("$.enabled").value(false));
        // 克隆体默认停用（即使带有效期），不应出现在过期提醒里
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.owner=='alice')]", hasSize(2)));

        // 5) 过期提醒：默认 7 天 → 已过期 + 3 小时 + 5 天（停用/永久/20 天均不列）
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("dev"))
                .andExpect(jsonPath("$.windowDays").value(7))
                .andExpect(jsonPath("$.summary.total").value(3))
                .andExpect(jsonPath("$.summary.expired").value(1))
                .andExpect(jsonPath("$.summary.upcoming").value(2))
                .andExpect(jsonPath("$.summary.withoutOwner").value(0))
                .andExpect(jsonPath("$.items", hasSize(3)))
                .andExpect(jsonPath("$.items[0].ruleId").value(expiredId))
                .andExpect(jsonPath("$.items[0].state").value("EXPIRED"))
                .andExpect(jsonPath("$.items[0].hoursLeft").value(lessThan(0)))
                .andExpect(jsonPath("$.items[0].owner").value("env-lead"))
                .andExpect(jsonPath("$.items[0].ownerSource").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.items[1].ruleId").value(soonId))
                .andExpect(jsonPath("$.items[1].ruleName").value("三小时后过期（改名）"))
                .andExpect(jsonPath("$.items[1].method").value("GET"))
                .andExpect(jsonPath("$.items[1].path").value("/soon"))
                .andExpect(jsonPath("$.items[1].state").value("UPCOMING"))
                .andExpect(jsonPath("$.items[1].owner").value("alice"))
                .andExpect(jsonPath("$.items[1].ownerSource").value("RULE"))
                .andExpect(jsonPath("$.items[2].ruleId").value(midId))
                .andExpect(jsonPath("$.items[2].ownerSource").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.items[2].owner").value("env-lead"))
                .andExpect(jsonPath("$.byOwner[0].owner").value("env-lead"))
                .andExpect(jsonPath("$.byOwner[0].ownerSource").value("ENVIRONMENT"))
                .andExpect(jsonPath("$.byOwner[0].total").value(2))
                .andExpect(jsonPath("$.byOwner[1].owner").value("alice"))
                .andExpect(jsonPath("$.byOwner[1].ownerSource").value("RULE"))
                .andExpect(jsonPath("$.byOwner[1].total").value(1))
                .andExpect(jsonPath("$.byOwner[1].ruleIds[0]").value(soonId));

        // 6) 窗口：1 天只看已过期 + 3 小时；30 天把 20 天的也纳入
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "dev").param("days", "1").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windowDays").value(1))
                .andExpect(jsonPath("$.summary.total").value(2))
                .andExpect(jsonPath("$.items[0].ruleId").value(expiredId))
                .andExpect(jsonPath("$.items[1].ruleId").value(soonId));
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "dev").param("days", "30").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.total").value(4))
                .andExpect(jsonPath("$.summary.expired").value(1))
                .andExpect(jsonPath("$.summary.upcoming").value(3))
                .andExpect(jsonPath("$.items[3].ruleId").value(farId))
                .andExpect(jsonPath("$.items[3].owner").value("bob"))
                .andExpect(jsonPath("$.items[3].ownerSource").value("RULE"))
                .andExpect(jsonPath("$.byOwner[?(@.owner=='bob')]", hasSize(1)));

        // 7) 项目负责人兜底：ops 环境未填规则责任人、环境责任人也为空时回退到项目负责人
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "ops").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.total").value(1))
                .andExpect(jsonPath("$.items[0].ruleId").value(opsRuleId))
                .andExpect(jsonPath("$.items[0].owner").value(project.getOwner()))
                .andExpect(jsonPath("$.items[0].ownerSource").value("PROJECT"))
                .andExpect(jsonPath("$.byOwner[0].owner").value(project.getOwner()));
        // 规则显式责任人优先于环境责任人
        mockMvc.perform(put("/api/http-rules/{id}/owner", opsRuleId)
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"owner\":\"dave\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "ops").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].owner").value("dave"))
                .andExpect(jsonPath("$.items[0].ownerSource").value("RULE"));

        // 8) 参数与权限边界
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "dev").param("days", "0").header("Host", "localhost"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message", containsString("1 到 90")));
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "dev").param("days", "91").header("Host", "localhost"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .header("Host", "localhost"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/projects/{id}/http-rules/expiry-reminders", projectId)
                        .param("environment", "nope").header("Host", "localhost"))
                .andExpect(status().isNotFound());

        // 9) 只读：过期提醒不修改规则、不产生调用日志
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id==" + soonId + ")].owner").value("alice"));
        assertThat(dev.getOwner()).isEqualTo("env-lead");
        assertThat(permanentId).isPositive();
        assertThat(disabledId).isPositive();
    }

    private long createRule(Long projectId, Long environmentId, String name, String path,
                            boolean enabled, Instant expiresAt) throws Exception {
        String payload = rulePayload(environmentId, name, path, enabled, expiresAt);
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "localhost").contentType("application/json").content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    private String rulePayload(Long environmentId, String name, String path, boolean enabled, Instant expiresAt) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"name\":\"").append(name).append("\",");
        sb.append("\"path\":\"").append(path).append("\",\"method\":\"GET\",\"statusCode\":200,");
        sb.append("\"contentType\":\"application/json\",\"responseBody\":\"{\\\"ok\\\":true}\",");
        sb.append("\"priority\":0,\"enabled\":").append(enabled).append(",");
        sb.append("\"environmentId\":").append(environmentId).append(",");
        if (expiresAt == null) {
            sb.append("\"permanent\":true");
        } else {
            sb.append("\"expiresAt\":\"").append(expiresAt).append("\",\"permanent\":false");
        }
        sb.append("}");
        return sb.toString();
    }
}
