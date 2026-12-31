package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentRecordingItem;
import com.example.mockplatform.dto.AgentRecordingUpload;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.service.ProjectService;
import com.example.mockplatform.service.RecordingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.hamcrest.Matchers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 录制流量批量转 mock 规则（backlog #1 / R24）：dry-run 预览、值级脱敏（手机号/身份证/卡号/
 * 邮箱/JWT/敏感键名）、敏感路径段泛化为 * 通配、批内去重、冲突三策略（skip/overwrite/duplicate）、
 * selector 批量选、原子写入与生产拒绝。生成的规则一律默认停用草稿。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:rec2rules;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.recording.max-body-bytes=65536",
        "mock.recording.max-entries=200",
        "mock.recording.retention-seconds=86400"
})
@AutoConfigureMockMvc
class RecordingsToRulesIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private RecordingService recordingService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @Test
    void previewMasksSensitiveValuesDedupesAndNeverWrites() throws Exception {
        Fixture f = fixture("rtrprev");
        ingest(f, item("GET", "/users/13800138000/orders", 200, "application/json",
                        "{\"total\":1,\"mobile\":\"13900139000\",\"contact\":\"a.b@example.com\","
                                + "\"accessToken\":\"secret-value\",\"pan\":\"4111111111111111\","
                                + "\"idcard\":\"110101199003072316\",\"note\":\"ok\"}", now(0)),
                item("GET", "/users/13800138000/orders", 200, "application/json",
                        "{\"total\":2}", now(-1)),
                item("GET", "/file/img", 200, "image/png", "PNGPNG", now(-2)));
        List<MockRecording> rows = recordingService.list(f.project(), f.env());
        long newest = rows.stream().filter(r -> r.getPath().equals("/users/13800138000/orders"))
                .findFirst().orElseThrow().getId();
        long stale = rows.stream().filter(r -> r.getPath().equals("/users/13800138000/orders"))
                .toList().get(1).getId();
        long binary = rows.stream().filter(r -> r.getPath().equals("/file/img"))
                .findFirst().orElseThrow().getId();

        MvcResult result = mockMvc.perform(toRules("/preview", f,
                        "{\"environmentId\":" + f.env().getId()
                                + ",\"recordingIds\":[" + stale + "," + newest + "," + binary + "]}"))
                .andExpect(status().isOk())
                .andReturn();
        String raw = result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        JsonNode body = JSON.readTree(raw);

        // 批内去重取最新（勾选顺序把旧的排前面也不能赢）、二进制响应被拒
        assertThat(body.at("/stats/creates").asInt()).isEqualTo(1);
        assertThat(body.at("/candidates/0/path").asText()).isEqualTo("/users/*/orders");
        assertThat(body.at("/candidates/0/action").asText()).isEqualTo("create");
        assertThat(body.at("/candidates/0/name").asText()).isEqualTo("录制 GET /users/*/orders");
        String kinds = kindsOf(body.at("/candidates/0/maskings"));
        // accessToken 在录制入库时已按字段名打成 ***，值级脱敏幂等跳过，不再重复计 key
        assertThat(kinds).contains("phone", "email", "card", "idcard");
        assertThat(body.at("/skipped/0/reasonCode").asText()).isEqualTo("BATCH_DUPLICATE");
        assertThat(body.at("/skipped/0/keptRecordingId").asLong()).isEqualTo(newest);
        assertThat(body.at("/skipped/1/reasonCode").asText()).isEqualTo("RESPONSE_BINARY");
        assertThat(raw).contains("默认停用且不设过期");

        // 预览不回显任何敏感明文，也不写入任何规则
        assertThat(raw).doesNotContain("13800138000").doesNotContain("13900139000")
                .doesNotContain("a.b@example.com").doesNotContain("4111111111111111")
                .doesNotContain("110101199003072316").doesNotContain("secret-value");
        assertThat(rulesOf(f)).isEmpty();
    }

    @Test
    void commitCreatesDisabledDraftAndServesMaskedBodyAfterEnable() throws Exception {
        Fixture f = fixture("rtrcreate");
        ingest(f, item("POST", "/order/create", 201, "application/json",
                "{\"orderNo\":\"O-1\",\"receiver\":\"13712345678\"}", now(0)));

        MvcResult result = mockMvc.perform(toRules("", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"recordingIds\":[" + onlyRecording(f).getId() + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].action").value("created"))
                .andExpect(jsonPath("$.results[0].enabled").value(false))
                .andExpect(jsonPath("$.results[0].maskings[0].kind").value("phone"))
                .andReturn();
        JsonNode body = JSON.readTree(result.getResponse().getContentAsByteArray());
        long ruleId = body.at("/results/0/ruleId").asLong();
        assertThat(rawOf(result)).doesNotContain("13712345678");

        HttpMockRule rule = ruleRepository.findById(ruleId).orElseThrow();
        assertThat(rule.getName()).isEqualTo("录制 POST /order/create");
        assertThat(rule.getStatusCode()).isEqualTo(201);
        assertThat(rule.getResponseBody()).doesNotContain("13712345678").contains("<REDACTED:phone>");
        assertThat(rule.getExpiresAt()).isNull();
        assertThat(rule.isEnabled()).isFalse();

        // 停用草稿不服务请求；启用后命中返回脱敏模板
        mockMvc.perform(post("/mock/" + f.project().getCode() + "/order/create")
                        .header("Host", "localhost").header("X-Mock-Env", "dev")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isNotFound());
        rule.setEnabled(true);
        ruleRepository.saveAndFlush(rule);
        mockMvc.perform(post("/mock/" + f.project().getCode() + "/order/create")
                        .header("Host", "localhost").header("X-Mock-Env", "dev")
                        .contentType("application/json").content("{}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.orderNo").value("O-1"))
                .andExpect(jsonPath("$.receiver").value("<REDACTED:phone>"));

        // 再次提交同一录制：默认 skip 策略下不产生第二条，也不改动已有规则
        mockMvc.perform(toRules("", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"recordingIds\":[" + onlyRecording(f).getId() + "]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isEmpty())
                .andExpect(jsonPath("$.skipped[0].reasonCode").value("EXISTING_RULE"))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("全部被跳过")));
        assertThat(rulesOf(f)).hasSize(1);
        assertThat(bodyOf(ruleId)).contains("O-1");
    }

    @Test
    void conflictStrategiesSkipOverwriteMergeAndDuplicate() throws Exception {
        Fixture f = fixture("rtrconflict");
        // 既有规则：带查询条件、启用中，名字与录制生成名不同
        long existingId = createRule(f, "{\"name\":\"既有下单规则\",\"path\":\"/order/create\","
                + "\"method\":\"POST\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"old\\\":true}\",\"matchQuery\":{\"trace\":\"1\"},"
                + "\"priority\":5,\"enabled\":true,\"environmentId\":" + f.env().getId()
                + ",\"permanent\":true}");
        // 既有复杂规则：带响应序列，批量覆盖必须被拒
        long seqId = createRule(f, "{\"name\":\"既有序列规则\",\"path\":\"/seq/cycle\","
                + "\"method\":\"GET\",\"statusCode\":200,\"contentType\":\"application/json\","
                + "\"responseBody\":\"{\\\"i\\\":0}\","
                + "\"responseSequence\":{\"mode\":\"loop\",\"steps\":[{\"statusCode\":200,"
                + "\"responseBody\":\"{\\\"i\\\":1}\"}]},"
                + "\"priority\":5,\"enabled\":true,\"environmentId\":" + f.env().getId()
                + ",\"permanent\":true}");
        ingest(f, item("POST", "/order/create", 202, "text/plain", "new body", now(0)),
                item("GET", "/seq/cycle", 200, "application/json", "{\"i\":9}", now(-1)));
        long orderRec = recordingForPath(f, "/order/create");
        long seqRec = recordingForPath(f, "/seq/cycle");
        String base = "{\"environmentId\":" + f.env().getId()
                + ",\"recordingIds\":[" + orderRec + "," + seqRec + "]";

        // skip（默认）：预览与提交都完全不碰既有规则
        mockMvc.perform(toRules("/preview", f, base + "}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates").isEmpty())
                .andExpect(jsonPath("$.skipped[0].reasonCode").value("EXISTING_RULE"))
                .andExpect(jsonPath("$.skipped[0].existingRuleId").value(existingId))
                .andExpect(jsonPath("$.skipped[1].reasonCode").value("EXISTING_RULE"));
        mockMvc.perform(toRules("", f, base + "}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.results").isEmpty());
        assertThat(bodyOf(existingId)).contains("\"old\":true");

        // overwrite：只合并响应字段，名称/条件/启用状态/优先级保留；复杂规则被拒并保留原样
        mockMvc.perform(toRules("", f, base + ",\"conflictStrategy\":\"overwrite\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].action").value("updated"))
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.skipped[0].reasonCode").value("EXISTING_COMPLEX"))
                .andExpect(jsonPath("$.skipped[0].existingRuleId").value(seqId));
        HttpMockRule merged = ruleRepository.findById(existingId).orElseThrow();
        assertThat(merged.getName()).isEqualTo("既有下单规则");
        assertThat(merged.getStatusCode()).isEqualTo(202);
        assertThat(merged.getContentType()).isEqualTo("text/plain");
        assertThat(merged.getResponseBody()).isEqualTo("new body");
        assertThat(merged.isEnabled()).isTrue();
        assertThat(merged.getMatchQuery()).contains("trace");
        assertThat(merged.getPriority()).isEqualTo(5);
        assertThat(bodyOf(seqId)).contains("\"i\":0");

        // duplicate：两条录制都与既有规则冲突，各在旁复制一份停用草稿
        long countBefore = rulesOf(f).size();
        mockMvc.perform(toRules("", f, base + ",\"conflictStrategy\":\"duplicate\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.results[0].action").value("created"))
                .andExpect(jsonPath("$.results[1].action").value("created"))
                .andExpect(jsonPath("$.candidates[0].action").value("create-duplicate"))
                .andExpect(jsonPath("$.candidates[0].existingRuleId").value(existingId))
                .andExpect(jsonPath("$.results[0].enabled").value(false))
                .andExpect(jsonPath("$.results[1].enabled").value(false));
        assertThat(rulesOf(f)).hasSize((int) countBefore + 2);
        // 既有规则仍是 overwrite 后的响应，未被 duplicate 改动
        assertThat(bodyOf(existingId)).isEqualTo("new body");
    }

    @Test
    void selectorFilteringAndRequestValidation() throws Exception {
        Fixture f = fixture("rtrsel");
        ingest(f, item("POST", "/a/1", 200, "application/json", "{}", now(-3)),
                item("GET", "/a/2", 200, "application/json", "{}", now(-2)),
                item("GET", "/b/3", 200, "application/json", "{}", now(-1)),
                item("GET", "/a/4", 200, "application/json", "{}", now(0)));

        // selector：path 大小写不敏感子串 + 默认取最新，limit 生效
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"selector\":{\"path\":\"/A\",\"limit\":2}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates[0].path").value("/a/4"))
                .andExpect(jsonPath("$.candidates[1].path").value("/a/2"))
                .andExpect(jsonPath("$.stats.requested").value(3))
                .andExpect(jsonPath("$.stats.creates").value(2));
        // method 过滤 + 时间窗：早于 from 的排除
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"selector\":{\"method\":\"post\",\"from\":\"" + now(-1) + "\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.candidates").isEmpty())
                .andExpect(jsonPath("$.stats.requested").value(0));
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"selector\":{\"method\":\"GET\"}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.creates").value(3));

        // 非法入参统一 400，且信息可自解释
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId() + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("请提供")));
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"recordingIds\":[1],\"selector\":{\"path\":\"/a\"}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("二选一")));
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"recordingIds\":[999999999]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.skipped[0].reasonCode").value("NOT_AVAILABLE"));
        mockMvc.perform(toRules("/preview", f, "{\"environmentId\":" + f.env().getId()
                        + ",\"recordingIds\":[1],\"conflictStrategy\":\"merge\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        Matchers.containsString("skip / overwrite / duplicate")));
        mockMvc.perform(toRules("/preview", f, "{\"recordingIds\":[1]}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void commitIdempotencyKeyReplaysRerunsAndRejectsDifferentPayload() throws Exception {
        Fixture f = fixture("rtridem");
        ingest(f, item("GET", "/idem/a", 200, "application/json", "{\"a\":1}", now(0)));
        long rec = recordingForPath(f, "/idem/a");
        String base = "{\"environmentId\":" + f.env().getId()
                + ",\"recordingIds\":[" + rec + "],\"conflictStrategy\":\"duplicate\"";

        // 预检携带幂等键也只是预检：零写入、不占用键
        mockMvc.perform(toRules("/preview", f, base + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.stats.creates").value(1));
        assertThat(rulesOf(f)).isEmpty();

        // 首次提交：真正创建 1 条，并标记 idempotentReplay=false
        MvcResult firstResult = mockMvc.perform(toRules("", f, base + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.idempotencyKey").value("key-1"))
                .andExpect(jsonPath("$.results.length()").value(1))
                .andReturn();
        long firstRuleId = JSON.readTree(firstResult.getResponse().getContentAsByteArray())
                .get("results").get(0).get("ruleId").asLong();
        assertThat(rulesOf(f)).hasSize(1);

        // 同键重跑（duplicate 策略最危险）：回放快照，不重复生成
        mockMvc.perform(toRules("", f, base + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.results.length()").value(1))
                .andExpect(jsonPath("$.results[0].ruleId").value(firstRuleId))
                .andExpect(jsonPath("$.message").value(Matchers.containsString("幂等命中")));
        assertThat(rulesOf(f)).hasSize(1);

        // 同键不同请求指纹（策略不同 / 来源不同）：409，不覆盖首次快照、不写入
        mockMvc.perform(toRules("", f, base.replace("duplicate", "skip")
                        + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.conflicts[0].idempotencyKey").value("key-1"));
        mockMvc.perform(toRules("", f, base.replace("\"recordingIds\":[" + rec + "]",
                        "\"selector\":{\"path\":\"/idem\"}")
                        + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isConflict());
        assertThat(rulesOf(f)).hasSize(1);
        // 指纹冲突后原键的快照仍有效
        mockMvc.perform(toRules("", f, base + ",\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true));

        // 不带幂等键保持旧行为：duplicate 再来一次就多一条
        mockMvc.perform(toRules("", f, base + "}")).andExpect(status().isOk());
        assertThat(rulesOf(f)).hasSize(2);

        // 非法幂等键字符：400
        mockMvc.perform(toRules("", f, base + ",\"idempotencyKey\":\"bad key\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("idempotencyKey")));
        // 超过 128 字符：400（DTO 校验）
        mockMvc.perform(toRules("", f, base + ",\"idempotencyKey\":\"" + "a".repeat(129) + "\"}"))
                .andExpect(status().isBadRequest());

        // 同键在另一环境互不影响
        Environment otherEnv = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("test", "test env", null, false));
        recordingService.ingest(f.project(), otherEnv, new AgentRecordingUpload(
                f.project().getCode(), otherEnv.getCode(), "agent-1",
                List.of(item("GET", "/idem/b", 200, "application/json", "{\"b\":2}", now(0)))));
        long otherRec = recordingService.list(f.project(), otherEnv).get(0).getId();
        mockMvc.perform(post("/api/projects/{id}/recordings/to-rules", f.project().getId())
                        .header("Host", "localhost").contentType("application/json")
                        .content("{\"environmentId\":" + otherEnv.getId()
                                + ",\"recordingIds\":[" + otherRec + "],"
                                + "\"idempotencyKey\":\"key-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.results.length()").value(1));
        assertThat(rulesOf(f)).hasSize(2);
    }

    @Test
    void productionEnvironmentRejectedWithoutWrites() throws Exception {
        Fixture f = fixture("rtrprod");
        Environment prod = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("prod", "prod env", null, true));
        ingest(f, item("GET", "/pay/x", 200, "application/json", "{\"ok\":true}", now(0)));
        String payload = "{\"environmentId\":" + prod.getId()
                + ",\"recordingIds\":[" + onlyRecording(f).getId() + "]}";
        mockMvc.perform(toRules("/preview", f, payload)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("生产环境禁止")));
        mockMvc.perform(toRules("", f, payload)).andExpect(status().isBadRequest());
        assertThat(rulesOf(f)).isEmpty();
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

    private void ingest(Fixture f, AgentRecordingItem... items) {
        recordingService.ingest(f.project(), f.env(), new AgentRecordingUpload(
                f.project().getCode(), f.env().getCode(), "agent-1", List.of(items)));
    }

    private AgentRecordingItem item(String method, String path, Integer status, String contentType,
                                    String body, Instant recordedAt) {
        return new AgentRecordingItem(method, path, null, null, null, null,
                Boolean.FALSE, Boolean.FALSE, status, null, body,
                Boolean.FALSE, Boolean.FALSE, contentType, 12L, recordedAt.toString());
    }

    private Instant now(int hoursOffset) {
        return Instant.now().plus(hoursOffset, ChronoUnit.HOURS);
    }

    private MockRecording onlyRecording(Fixture f) {
        List<MockRecording> rows = recordingService.list(f.project(), f.env());
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    private long recordingForPath(Fixture f, String path) {
        return recordingService.list(f.project(), f.env()).stream()
                .filter(r -> path.equals(r.getPath())).map(MockRecording::getId)
                .findFirst().orElseThrow();
    }

    private RequestBuilder toRules(String suffix, Fixture f, String payload) {
        return post("/api/projects/{id}/recordings/to-rules" + suffix, f.project().getId())
                .header("Host", "localhost")
                .contentType("application/json")
                .content(payload);
    }

    private long createRule(Fixture f, String payload) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/{id}/http-rules", f.project().getId())
                        .header("Host", "localhost").contentType("application/json").content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsByteArray()).get("id").asLong();
    }

    private List<HttpMockRule> rulesOf(Fixture f) {
        return ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                f.project().getId(), f.env().getId());
    }

    private String rawOf(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String bodyOf(long ruleId) {
        Optional<HttpMockRule> rule = ruleRepository.findById(ruleId);
        return rule.map(HttpMockRule::getResponseBody).orElse("");
    }

    private String kindsOf(JsonNode maskings) {
        StringBuilder sb = new StringBuilder();
        maskings.forEach(m -> sb.append(m.get("kind").asText()).append(' '));
        return sb.toString();
    }
}
