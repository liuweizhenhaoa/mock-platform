package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HAR 流量文件导入（R27）：格式校验、逐条跳过原因码、值级脱敏与路径泛化、批内去重（后者胜）、
 * 预检零写入、提交生成停用草稿并真实命中、冲突三策略、复杂规则拒覆盖与生产拒绝。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:harimport;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HarImportIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @Test
    void previewValidatesSkipsBadEntriesRedactsAndNeverWrites() throws Exception {
        Fixture f = fixture("HARPVW");

        // 形状校验类 400
        mockMvc.perform(har("/preview", f, "{\"environmentId\":" + f.env().getId() + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("HAR 文件格式不合法")));
        mockMvc.perform(har("/preview", f, "{\"environmentId\":" + f.env().getId() + ",\"har\":{\"log\":{}}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("log.entries")));
        ArrayNode empty = entries();
        mockMvc.perform(har("/preview", f, harBody(f.env().getId(), empty, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("log.entries 为空")));
        ArrayNode tooMany = entries();
        for (int i = 0; i < 201; i++) {
            tooMany.add(entry("GET", "https://api.example.com/x/" + i, 200, "application/json",
                    "{\"i\":" + i + "}", null));
        }
        mockMvc.perform(har("/preview", f, harBody(f.env().getId(), tooMany, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("最多导入 200 条")));
        mockMvc.perform(har("/preview", f, harBody(f.env().getId(), entries().add(
                        entry("GET", "https://api.example.com/a", 200, "application/json", "{}", null)), "merge")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("skip / overwrite / duplicate")));

        // 混合条目：2 条有效（其中 1 组批内重复保留最后一条）+ 各类跳过
        ArrayNode list = entries();
        list.add(entry("GET", "https://api.example.com/users/13800138000/orders?page=1", 200,
                "application/json; charset=utf-8",
                "{\"total\":1,\"mobile\":\"13900139000\",\"contact\":\"a.b@example.com\"}",
                """
                [{"name":"X-Trace","value":"ref 13900139000"},{"name":"X-Page","value":"2"}]"""));
        list.add(entry("GET", "https://api.example.com/users/13800138000/orders?page=2", 200,
                "application/json",
                "{\"total\":2,\"mobile\":\"13900139000\",\"contact\":\"a.b@example.com\"}",
                """
                [{"name":"X-Trace","value":"ref 13900139000"},{"name":"X-Page","value":"2"}]"""));
        ObjectNode noUrl = (ObjectNode) entry("GET", "https://api.example.com/whatever", 200,
                "application/json", "{}", null);
        ((ObjectNode) noUrl.get("request")).remove("url");
        list.add(noUrl);
        list.add(entry("GET", "wss://api.example.com/socket", 101, "application/json", "{}", null));
        list.add(entry("GET", "https://api.example.com/down", 0, "application/json", "", null));
        list.add(entry("GET", "https://api.example.com/img", 200, "image/png", "QUJD", "base64"));
        list.add(entry("GET", "https://api.example.com/pic", 200, "image/png", "PNG", null));
        ObjectNode noContent = (ObjectNode) entry("GET", "https://api.example.com/nocontent", 200,
                "application/json", "{}", null);
        ((ObjectNode) noContent.get("response")).remove("content");
        list.add(noContent);
        list.add(entry("POST", "https://api.example.com/orders/create", 201, "application/json",
                "{\"no\":\"A1\",\"card\":\"4111111111111111\"}", null));
        list.add(entry("GET", "https://api.example.com/", 200, "text/html", "<html></html>", null));
        // 不同手机号但脱敏后路径相同 → 与先转换的 /users/*/orders 冲突
        list.add(entry("GET", "https://api.example.com/users/13700137000/orders", 200,
                "application/json", "{\"total\":3}", null));

        long countBefore = ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), f.env().getId()).size();
        MvcResult result = mockMvc.perform(har("/preview", f,
                        harBody(f.env().getId(), list, "skip")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.source").value("har"))
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.stats.requested").value(11))
                .andExpect(jsonPath("$.stats.creates").value(2))
                .andExpect(jsonPath("$.stats.updates").value(0))
                .andReturn();
        String raw = rawOf(result);
        JsonNode body = JSON.readTree(raw);
        // 候选：/users/*/orders（保留最后一条 total=2，路径敏感段泛化，X-Trace 丢弃 X-Page 保留）+ POST /orders/create
        JsonNode users = body.get("candidates").get(0);
        assertThat(users.get("path").asText()).isEqualTo("/users/*/orders");
        assertThat(users.get("name").asText()).isEqualTo("HAR GET /users/*/orders");
        assertThat(users.get("entryIndex").asInt()).isEqualTo(2);
        assertThat(users.get("statusCode").asInt()).isEqualTo(200);
        assertThat(users.get("contentType").asText()).isEqualTo("application/json");
        assertThat(users.get("maskings").toString()).contains("phone").contains("email");
        JsonNode create = body.get("candidates").get(1);
        assertThat(create.get("method").asText()).isEqualTo("POST");
        assertThat(create.get("path").asText()).isEqualTo("/orders/create");
        assertThat(create.get("statusCode").asInt()).isEqualTo(201);
        assertThat(create.get("entryIndex").asInt()).isEqualTo(9);
        // 跳过明细覆盖所有原因码
        String reasons = body.get("skipped").toString();
        assertThat(reasons).contains("INVALID_ENTRY").contains("UNSUPPORTED_URL")
                .contains("NO_RESPONSE").contains("RESPONSE_BINARY").contains("RESPONSE_SKIPPED")
                .contains("INVALID_PATH").contains("BATCH_DUPLICATE");
        // 预览响应与跳过往返都不含敏感明文
        assertThat(raw).doesNotContain("13800138000").doesNotContain("13900139000")
                .doesNotContain("13700137000").doesNotContain("a.b@example.com")
                .doesNotContain("4111111111111111");
        // 预检零写入
        assertThat(ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), f.env().getId())).hasSize((int) countBefore);
    }

    @Test
    void importCreatesDisabledDraftsAndHonoursConflictStrategies() throws Exception {
        Fixture f = fixture("HARIMP");
        ArrayNode list = entries();
        list.add(entry("GET", "https://api.example.com/users/13800138000/orders", 200,
                "application/json", "{\"total\":2,\"mobile\":\"13900139000\"}",
                "[{\"name\":\"X-Page\",\"value\":\"2\"},{\"name\":\"Set-Cookie\",\"value\":\"sid=1\"}]"));
        list.add(entry("POST", "https://api.example.com/orders/create", 201, "application/json",
                "{\"no\":\"A1\"}", null));
        list.add(entry("GET", "https://api.example.com/seq/cycle", 200, "application/json",
                "{\"i\":9}", null));

        // 既有复杂规则（带响应序列）：overwrite 必须拒覆盖
        long seqRuleId = createRule(f, "{\"name\":\"既有序列规则\",\"path\":\"/seq/cycle\",\"method\":\"GET\","
                + "\"statusCode\":200,\"contentType\":\"application/json\",\"responseBody\":\"{\\\"i\\\":0}\","
                + "\"responseSequence\":{\"mode\":\"loop\",\"steps\":[{\"statusCode\":200,"
                + "\"responseBody\":\"{\\\"i\\\":1}\"}]},\"priority\":5,\"enabled\":true,"
                + "\"targetHost\":\"api.example.com\","
                + "\"environmentId\":" + f.env().getId() + ",\"permanent\":true}");

        // 首次提交：3 条全部生成停用草稿（无冲突策略 skip，但 /seq/cycle 不存在时才生成——这里先清掉复杂规则再测）
        ArrayNode first = entries();
        first.add(entry("GET", "https://api.example.com/users/13800138000/orders", 200,
                "application/json", "{\"total\":2,\"mobile\":\"13900139000\"}",
                "[{\"name\":\"X-Page\",\"value\":\"2\"},{\"name\":\"Set-Cookie\",\"value\":\"sid=1\"}]"));
        first.add(entry("POST", "https://api.example.com/orders/create", 201, "application/json",
                "{\"no\":\"A1\"}", null));
        MvcResult commit = mockMvc.perform(har("/import", f, harBody(f.env().getId(), first, "skip")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(false))
                .andExpect(jsonPath("$.results.length()").value(2))
                .andExpect(jsonPath("$.results[0].action").value("created"))
                .andExpect(jsonPath("$.results[0].enabled").value(false))
                .andExpect(jsonPath("$.results[1].enabled").value(false))
                .andExpect(jsonPath("$.message").value(containsString("HAR")))
                .andReturn();
        JsonNode results = JSON.readTree(rawOf(commit)).get("results");
        long usersRuleId = results.get(0).get("ruleId").asLong();
        long createRuleId = results.get(1).get("ruleId").asLong();
        HttpMockRule usersRule = ruleRepository.findById(usersRuleId).orElseThrow();
        assertThat(usersRule.isEnabled()).isFalse();
        assertThat(usersRule.getResponseBody()).contains("REDACTED:phone").doesNotContain("13900139000");
        assertThat(usersRule.getResponseHeaders()).containsKey("X-Page").doesNotContainKey("Set-Cookie");
        assertThat(usersRule.getTargetHost()).isEqualTo("api.example.com");

        // 启用后真实命中：通配路径 /users/*/orders 接住带手机号的请求，返回脱敏占位符
        enableRule(usersRuleId);
        MvcResult hit = mockMvc.perform(get("/mock/" + f.project().getCode() + "/users/13800138000/orders")
                        .header("Host", "localhost").header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Rule-Id", String.valueOf(usersRuleId)))
                .andReturn();
        String hitBody = hit.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(hitBody).contains("REDACTED:phone").doesNotContain("13900139000").contains("\"total\":2");
        enableRule(createRuleId);

        // 再导入同一 HAR（默认 skip）：已有规则全部跳过，不写入；路径回显已脱敏
        mockMvc.perform(har("/import", f, harBody(f.env().getId(), first, "skip")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isEmpty())
                .andExpect(jsonPath("$.skipped.length()").value(2))
                .andExpect(jsonPath("$.skipped[0].reasonCode").value("EXISTING_RULE"))
                .andExpect(jsonPath("$.skipped[0].existingRuleId").value(usersRuleId))
                .andExpect(jsonPath("$.message").value(containsString("没有可写入")));

        // overwrite：只替换响应字段（状态码/响应体），名称保留
        ArrayNode overwrite = entries();
        overwrite.add(entry("POST", "https://api.example.com/orders/create", 202, "text/plain",
                "new body", null));
        mockMvc.perform(har("/import", f, harBody(f.env().getId(), overwrite, "overwrite")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.results[0].action").value("updated"))
                .andExpect(jsonPath("$.results[0].ruleId").value(createRuleId));
        HttpMockRule merged = ruleRepository.findById(createRuleId).orElseThrow();
        assertThat(merged.getStatusCode()).isEqualTo(202);
        assertThat(merged.getResponseBody()).isEqualTo("new body");
        assertThat(merged.isEnabled()).isTrue();

        // overwrite 撞上带响应序列的复杂规则：跳过 EXISTING_COMPLEX 且原规则不变
        MvcResult complexSkip = mockMvc.perform(har("/import", f, harBody(f.env().getId(), list, "overwrite")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results.length()").value(2))
                .andReturn();
        JsonNode complexBody = JSON.readTree(rawOf(complexSkip));
        JsonNode skipped = complexBody.get("skipped");
        assertThat(skipped).hasSize(1);
        assertThat(skipped.get(0).get("reasonCode").asText()).isEqualTo("EXISTING_COMPLEX");
        assertThat(skipped.get(0).get("existingRuleId").asLong()).isEqualTo(seqRuleId);
        assertThat(skipped.get(0).get("existingRuleName").asText()).isEqualTo("既有序列规则");
        assertThat(ruleRepository.findById(seqRuleId).orElseThrow().getResponseBody()).contains("\"i\":0");

        // duplicate：对已有规则在旁新建停用副本（update 跳过复杂规则，另两条各生成一条副本）
        long before = ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), f.env().getId()).size();
        mockMvc.perform(har("/import", f, harBody(f.env().getId(), first, "duplicate")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].action").value("create-duplicate"))
                .andExpect(jsonPath("$.results.length()").value(2))
                .andExpect(jsonPath("$.results[0].enabled").value(false));
        assertThat(ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), f.env().getId())).hasSize((int) before + 2);

        // 生产环境预检与提交都被拒且零写入
        Environment prod = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("prodrun", "prod", null, true));
        long prodBefore = ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), prod.getId()).size();
        mockMvc.perform(har("/preview", f.project(), prod.getId(), first, "skip"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(har("/import", f.project(), prod.getId(), first, "skip"))
                .andExpect(status().isBadRequest());
        assertThat(ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), prod.getId())).hasSize((int) prodBefore);
    }

    // ------------------------------------------------------------------ helpers

    private record Fixture(Project project, Environment env) {
    }

    private Fixture fixture(String code) {
        Project project = projectService.create(new ProjectRequest(
                code + System.nanoTime() % 1_000_000L, code + " test", null));
        Environment env = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "dev env", null, false));
        return new Fixture(project, env);
    }

    private ArrayNode entries() {
        return JSON.createArrayNode();
    }

    private ObjectNode entry(String method, String url, int status, String mime, String body, String headersJson) {
        ObjectNode entry = JSON.createObjectNode();
        ObjectNode request = entry.putObject("request");
        request.put("method", method);
        request.put("url", url);
        ObjectNode response = entry.putObject("response");
        response.put("status", status);
        ObjectNode content = response.putObject("content");
        if (mime != null) {
            content.put("mimeType", mime);
        }
        if (body != null) {
            content.put("text", body);
        }
        if ("base64".equals(headersJson)) {
            // entry(..., "base64")：借用 headersJson 参数位标记 base64 二进制响应
            content.put("encoding", "base64");
        } else if (headersJson != null) {
            try {
                response.set("headers", JSON.readTree(headersJson));
            } catch (Exception e) {
                throw new IllegalArgumentException(e);
            }
        }
        return entry;
    }

    private String harBody(long envId, ArrayNode entries, String strategy) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        root.put("environmentId", envId);
        if (entries != null) {
            ObjectNode har = root.putObject("har");
            ObjectNode log = har.putObject("log");
            log.set("entries", entries);
        }
        if (strategy != null) {
            root.put("conflictStrategy", strategy);
        }
        return JSON.writeValueAsString(root);
    }

    private org.springframework.test.web.servlet.RequestBuilder har(String suffix, Fixture f, String body) {
        return har(suffix, f.project(), f.env().getId(), body);
    }

    private org.springframework.test.web.servlet.RequestBuilder har(String suffix, Project project,
                                                                    Long envId, ArrayNode entries,
                                                                    String strategy) throws Exception {
        return har(suffix, project, envId, harBody(envId, entries, strategy));
    }

    private org.springframework.test.web.servlet.RequestBuilder har(String suffix, Project project,
                                                                    Long envId, String body) {
        return post("/api/projects/{id}/recordings/har" + suffix, project.getId())
                .header("Host", "localhost").contentType("application/json").content(body);
    }

    private long createRule(Fixture f, String payload) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", f.project().getId())
                        .header("Host", "localhost").contentType("application/json").content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    /** 通过与前端一致的 PUT /api/http-rules/{ruleId} 启用导入生成的停用草稿。 */
    private void enableRule(long ruleId) throws Exception {
        HttpMockRule rule = ruleRepository.findById(ruleId).orElseThrow();
        ObjectNode payload = JSON.createObjectNode();
        payload.put("name", rule.getName());
        payload.put("path", rule.getPath());
        payload.put("method", rule.getMethod());
        payload.put("statusCode", rule.getStatusCode());
        payload.put("contentType", rule.getContentType());
        payload.put("responseBody", rule.getResponseBody());
        payload.set("responseHeaders", JSON.valueToTree(rule.getResponseHeaders()));
        payload.put("priority", rule.getPriority());
        payload.put("enabled", true);
        payload.put("environmentId", rule.getEnvironmentId());
        payload.put("permanent", true);
        if (rule.getTargetHost() != null) {
            payload.put("targetHost", rule.getTargetHost());
        }
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/http-rules/{ruleId}", ruleId)
                        .header("Host", "localhost").contentType("application/json")
                        .content(JSON.writeValueAsString(payload)))
                .andExpect(status().isOk());
    }

    private String rawOf(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
