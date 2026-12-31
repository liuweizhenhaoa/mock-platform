package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.service.ProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 自监控（R36）：GET /api/self-check 免登录、只读、每项检查独立容错。
 * 默认 UP；真实 /mock 命中后 lastHour 增加；未命中请求计入 lastHourUnmatched。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:selfcheck;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class SelfCheckIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;

    @Test
    void reportsStructuredChecksAndCountsTraffic() throws Exception {
        MvcResult before = mockMvc.perform(get("/api/self-check").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("mock-platform"))
                .andExpect(jsonPath("$.checkedAt").exists())
                .andExpect(jsonPath("$.checks.database.status").value("ok"))
                .andExpect(jsonPath("$.checks.database.projects").value(org.hamcrest.Matchers.greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.checks.invocationLog.status").value("ok"))
                .andExpect(jsonPath("$.checks.ruleVersions.total").value(org.hamcrest.Matchers.greaterThanOrEqualTo(0)))
                .andExpect(jsonPath("$.checks.recycleBin.total").value(org.hamcrest.Matchers.greaterThanOrEqualTo(0)))
                .andReturn();
        String body = before.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(body).contains("lastHour").contains("lastHourUnmatched");

        // 制造一次命中 + 一次未命中的 /mock 流量
        Project project = projectService.create(new ProjectRequest(
                "SC" + (System.nanoTime() % 100_000L), "self check traffic", null));
        Long projectId = project.getId();
        Environment env = projectService.createEnvironment(projectId,
                new EnvironmentRequest("dev", "dev env", null, false));
        String rule = """
                {"name":"ping","path":"/api/ping","method":"GET","statusCode":200,
                 "contentType":"application/json","responseBody":"{\\"pong\\":true}",
                 "priority":10,"environmentId":%d,"permanent":true}
                """.formatted(env.getId());
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId).header("Host", "localhost")
                        .contentType("application/json").content(rule))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/mock/{code}/api/ping", project.getCode()).header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/mock/{code}/api/nothing-here", project.getCode()).header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isNotFound());

        MvcResult after = mockMvc.perform(get("/api/self-check").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andReturn();
        String afterBody = after.getResponse().getContentAsString(StandardCharsets.UTF_8);
        int lastHourBefore = extractInt(body, "\"lastHour\":");
        int lastHourAfter = extractInt(afterBody, "\"lastHour\":");
        assertThat(lastHourAfter).isGreaterThanOrEqualTo(lastHourBefore + 2);
        assertThat(extractInt(afterBody, "\"lastHourUnmatched\":")).isGreaterThanOrEqualTo(1);
    }

    private int extractInt(String json, String key) {
        int index = json.indexOf(key);
        if (index < 0) return 0;
        int start = index + key.length();
        int end = start;
        while (end < json.length() && (Character.isDigit(json.charAt(end)))) end++;
        return Integer.parseInt(json.substring(start, end));
    }
}
