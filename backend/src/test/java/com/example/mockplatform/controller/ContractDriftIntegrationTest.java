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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 契约漂移主动提示（R35）：契约同步成功后保存快照；GET /http-rules/contract/status 用快照与
 * 当前规则比对——契约有但规则缺失 missing、契约响应与规则内容不一致 drift、文档外启用规则 extra、
 * 一致 ok。无快照环境返回 hasSnapshot=false；缺 environment 400；未知环境 404；检查只读。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:contractdrift;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class ContractDriftIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;

    private static final String SPEC = """
            {
              "openapi": "3.0.3",
              "info": {"title": "pets", "version": "1.0"},
              "paths": {
                "/api/pets": {"get": {"responses": {"200": {"content": {"application/json":
                  {"example": {"code": 0, "data": [{"id": "p-1", "name": "猫"}]}}}}}}},
                "/api/orders": {"post": {"responses": {"200": {"content": {"application/json":
                  {"example": {"code": 0, "data": {"orderId": "ORD-1"}}}}}}}}
              }
            }
            """;

    @Test
    void detectsMissingDriftAndExtraAgainstSnapshot() throws Exception {
        Project project = projectService.create(new ProjectRequest(
                "DRIFT" + (System.nanoTime() % 100_000L), "contract drift test", null));
        Long projectId = project.getId();
        Environment dev = projectService.createEnvironment(projectId,
                new EnvironmentRequest("dev", "dev env", null, false));
        Environment ops = projectService.createEnvironment(projectId,
                new EnvironmentRequest("ops", "ops env", null, false));

        // 无快照环境：hasSnapshot=false，不抛错
        mockMvc.perform(get("/api/projects/{id}/http-rules/contract/status", projectId)
                        .param("environment", "ops").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasSnapshot").value(false))
                .andExpect(jsonPath("$.environment").value("ops"));

        // 契约同步（补缺失规则）：成功后保存快照
        MvcResult syncResult = mockMvc.perform(multipart("/api/projects/{id}/http-rules/contract/sync", projectId)
                        .file(new MockMultipartFile("file", "openapi.json", MediaType.APPLICATION_JSON_VALUE,
                                SPEC.getBytes(StandardCharsets.UTF_8)))
                        .param("environmentId", String.valueOf(dev.getId()))
                        .param("createMissing", "true")
                        .param("updateChanged", "false")
                        .param("disableExtra", "false")
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.created").value(2))
                .andReturn();
        assertThat(syncResult.getResponse().getStatus()).isEqualTo(200);

        // 快照检查：全部一致 → clean=true
        MvcResult statusResult = mockMvc.perform(get("/api/projects/{id}/http-rules/contract/status", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasSnapshot").value(true))
                .andExpect(jsonPath("$.snapshot.sourceName").value("openapi.json"))
                .andExpect(jsonPath("$.snapshot.operationCount").value(2))
                .andExpect(jsonPath("$.snapshot.uploadedBy").value("local"))
                .andExpect(jsonPath("$.summary.contractOperations").value(2))
                .andExpect(jsonPath("$.summary.ok").value(2))
                .andExpect(jsonPath("$.summary.missing").value(0))
                .andExpect(jsonPath("$.summary.drift").value(0))
                .andExpect(jsonPath("$.summary.extra").value(0))
                .andExpect(jsonPath("$.summary.clean").value(true))
                .andExpect(jsonPath("$.missing", org.hamcrest.Matchers.hasSize(0)))
                .andExpect(jsonPath("$.drift", org.hamcrest.Matchers.hasSize(0)))
                .andReturn();
        JsonNode body = JSON.readTree(statusResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.get("checkedAt")).isNotNull();

        // 找到两条同步出来的规则
        MvcResult rulesResult = mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk()).andReturn();
        JsonNode rules = JSON.readTree(rulesResult.getResponse().getContentAsString(StandardCharsets.UTF_8));
        long petsId = 0;
        long ordersId = 0;
        for (JsonNode rule : rules) {
            if ("/api/pets".equals(rule.get("path").asText())) {
                petsId = rule.get("id").asLong();
            }
            if ("/api/orders".equals(rule.get("path").asText())) {
                ordersId = rule.get("id").asLong();
            }
        }
        assertThat(petsId).isPositive();
        assertThat(ordersId).isPositive();

        // 漂移：修改 /api/pets 的响应体（契约示例不变）
        String update = """
                {"name":"宠物列表","path":"/api/pets","method":"GET","statusCode":200,
                 "contentType":"application/json",
                 "responseBody":"{\\"code\\":0,\\"data\\":[{\\"id\\":\\"p-9\\",\\"name\\":\\"狗\\"}]}",
                 "priority":10,"environmentId":%d,"permanent":true}
                """.formatted(dev.getId());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/http-rules/{id}", petsId).header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON).content(update))
                .andExpect(status().isOk());

        // 缺失：删除 /api/orders 的规则
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .delete("/api/http-rules/{id}", ordersId).header("Host", "localhost"))
                .andExpect(status().isOk());

        // 文档外：新增一条契约里没有的规则
        String extra = """
                {"name":"文档外规则","path":"/api/extra","method":"GET","statusCode":200,
                 "contentType":"application/json","responseBody":"{\\"ok\\":true}",
                 "priority":5,"environmentId":%d,"permanent":true}
                """.formatted(dev.getId());
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId).header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON).content(extra))
                .andExpect(status().isCreated());

        // 再次检查：drift=1（pets）、missing=1（orders）、extra=1（/api/extra）、ok=0、clean=false
        mockMvc.perform(get("/api/projects/{id}/http-rules/contract/status", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.missing").value(1))
                .andExpect(jsonPath("$.summary.drift").value(1))
                .andExpect(jsonPath("$.summary.extra").value(1))
                .andExpect(jsonPath("$.summary.ok").value(0))
                .andExpect(jsonPath("$.summary.clean").value(false))
                .andExpect(jsonPath("$.missing[0].path").value("/api/orders"))
                .andExpect(jsonPath("$.drift[0].path").value("/api/pets"))
                .andExpect(jsonPath("$.drift[0].ruleId").value(petsId))
                .andExpect(jsonPath("$.extra[0].path").value("/api/extra"));

        // 参数边界：缺 environment 400、未知环境 404
        mockMvc.perform(get("/api/projects/{id}/http-rules/contract/status", projectId)
                        .header("Host", "localhost"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/projects/{id}/http-rules/contract/status", projectId)
                        .param("environment", "nope").header("Host", "localhost"))
                .andExpect(status().isNotFound());

        // 只读：漂移检查没有改规则数量（1 条同步 + 1 条文档外）
        mockMvc.perform(get("/api/projects/{id}/http-rules", projectId)
                        .param("environment", "dev").header("Host", "localhost"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", org.hamcrest.Matchers.hasSize(2)));
    }
}
