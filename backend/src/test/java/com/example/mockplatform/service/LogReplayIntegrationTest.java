package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.PublishRequest;
import com.example.mockplatform.dto.PublishResponse;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Round-4 log replay: every recorded call type gets an honest replay story built on the engines
 * that already produce the evidence chain — HTTP re-dispatches through the live mock chain (a new
 * log row with real {@code X-Mock-*} headers follows), MQ re-publishes through the same publish
 * path as the console, and METHOD is a dry run through the shared {@link MethodEvaluationService}
 * (so it writes no log and can never drift from the agent-side candidate mirror). Records that
 * cannot be replayed must come back with a structured reason + advice, never a bare failure.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:log-replay;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class LogReplayIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private MqService mqService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private LogService logService;
    @Autowired
    private LogReplayService logReplayService;

    @Test
    void anHttpLogReplaysThroughTheLiveChainCarryingEvidenceAndLeavingANewLogRow() throws IOException {
        Project project = project("REPLAYHTTP");
        HttpMockRule rule = httpRuleService.create(project.getId(), rule("plain", "/pay/replay", 200,
                "{\"order\":\"created\"}", 0, null));

        HttpURLConnection probe = open("POST", "/mock/" + project.getCode() + "/pay/replay");
        probe.setRequestProperty("X-Biz-Id", "order-9");
        probe.setRequestProperty("Authorization", "Bearer should-be-masked");
        probe.setRequestProperty("Content-Type", "application/json");
        probe.setDoOutput(true);
        probe.getOutputStream().write("{\"n\":1}".getBytes(StandardCharsets.UTF_8));
        assertThat(probe.getResponseCode()).isEqualTo(200);
        readQuietly(probe);

        List<InvocationLog> first = logs(project.getId(), "HTTP");
        assertThat(first).hasSize(1);

        Map<String, Object> row = logReplayService.replay(project.getId(), first.get(0).getId(), port);

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("kind", "HTTP")
                .containsEntry("mode", "LIVE")
                .containsEntry("status", 200L)
                .containsEntry("matched", true)
                .containsEntry("ruleId", rule.getId())
                .containsEntry("type", "HTTP")
                .containsEntry("environment", "default");
        assertThat((String) row.get("traceId")).isNotBlank();
        assertThat((String) row.get("bodyPreview")).contains("created");
        // 授权头在日志里已被脱敏，重放必须跳过它而不是伪造密钥发出去。
        assertThat(row).containsEntry("skippedMaskedHeaders", 1);

        // The replay went through the real chain, so it left its own log row under its own trace id.
        List<InvocationLog> after = logs(project.getId(), "HTTP");
        assertThat(after).hasSize(2);
        InvocationLog replayed = after.stream()
                .filter(l -> row.get("traceId").equals(l.getTraceId()))
                .findFirst().orElseThrow();
        assertThat(replayed.isMatched()).isTrue();
        assertThat(replayed.getRuleId()).isEqualTo(rule.getId());
        assertThat(replayed.getRequestBody()).isEqualTo("{\"n\":1}");
        assertThat(replayed.getRequestPath()).isEqualTo("/pay/replay");
        assertThat(replayed.getRequestHeaders()).contains("x-biz-id: order-9");
        assertThat(replayed.getRequestHeaders()).doesNotContain("should-be-masked");
    }

    @Test
    void aFaultRuleReplayReportsTheHeadersAndExplainsTheTruncatedBodyAsExpected() throws IOException {
        Project project = project("REPLAYFAULT");
        httpRuleService.create(project.getId(), rule("broken", "/pay/broken", 200,
                "{\"order\":\"created\"}", 0, new FaultInjection("reset", null)));

        HttpURLConnection probe = open("GET", "/mock/" + project.getCode() + "/pay/broken");
        assertThat(probe.getResponseCode()).isEqualTo(200); // headers arrive, the body never does
        readQuietly(probe);

        List<InvocationLog> recorded = logs(project.getId(), "HTTP");
        assertThat(recorded).hasSize(1);

        Map<String, Object> row = logReplayService.replay(project.getId(), recorded.get(0).getId(), port);

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("matched", true)
                .containsEntry("status", 200L);
        assertThat((String) row.get("note")).contains("故障注入").contains("截断");
        assertThat(logs(project.getId(), "HTTP")).hasSize(2);
    }

    @Test
    void anMqPublishLogRepublishesToTheSameTopicThroughTheExistingEngine() {
        Project project = project("REPLAYMQ");
        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("orders.replay", null));
        mqService.createRule(topic.getId(), new MqRuleRequest("reply-1001", "CONTAINS", "1001",
                "{\"acked\":true}", 0, true, null, true, null));

        PublishResponse original = mqService.publish(topic.getId(),
                new PublishRequest("{\"orderId\":\"1001\"}", null), "default");
        assertThat(original.replies()).hasSize(1);

        List<InvocationLog> mqLogs = logs(project.getId(), "MQ");
        assertThat(mqLogs).hasSize(1);

        Map<String, Object> row = logReplayService.replay(project.getId(), mqLogs.get(0).getId(), port);

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("kind", "MQ")
                .containsEntry("mode", "LIVE")
                .containsEntry("matched", true)
                .containsEntry("topicId", topic.getId())
                .containsEntry("topicName", "orders.replay")
                .containsEntry("matchedRuleName", "reply-1001");
        assertThat(row.get("producedMessageId")).isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> replies = (List<Map<String, Object>>) row.get("replies");
        assertThat(replies).hasSize(1);
        assertThat(replies.get(0)).containsEntry("matchedRuleId", original.replies().get(0).getMatchedRuleId());
        assertThat((String) row.get("note")).contains("消息已重新发布");

        // Republishing leaves the same traces the publish console does: one more MQ log row.
        assertThat(logs(project.getId(), "MQ")).hasSize(2);
    }

    @Test
    void mqRecordsWithoutATopicOrContentRefuseWithActionableAdvice() {
        Project project = project("REPLAYMQBAD");
        logService.record(project.getId(), "default", "MQ", "publish ghost-topic", false, null, null,
                "NO_RULE", "content=whatever", null, "content=whatever", "no auto reply", 3L);
        logService.record(project.getId(), "default", "MQ", "publish known-but-empty", false, null, null,
                "NO_RULE", "content=", null, null, "no auto reply", 1L);

        List<InvocationLog> mqLogs = logs(project.getId(), "MQ");
        Map<String, Object> noTopic = logReplayService.replay(project.getId(),
                mqLogs.stream().filter(l -> l.getTarget().contains("ghost")).findFirst().orElseThrow().getId(), port);
        assertThat(noTopic)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "NO_TOPIC");
        assertThat((String) noTopic.get("advice")).contains("MQ Mock");

        Map<String, Object> noContent = logReplayService.replay(project.getId(),
                mqLogs.stream().filter(l -> l.getTarget().contains("known-but-empty")).findFirst().orElseThrow().getId(), port);
        // The topic does not exist here either, so the topic refusal wins; an existing topic with
        // an empty body is covered by NO_CONTENT below.
        assertThat(noContent).containsEntry("replayable", false);

        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("empty.body", null));
        logService.record(project.getId(), "default", "MQ", "publish empty.body", false, null, null,
                "NO_RULE", "content=", null, null, "no auto reply", 1L);
        Map<String, Object> blankBody = logReplayService.replay(project.getId(),
                logs(project.getId(), "MQ").stream()
                        .filter(l -> "publish empty.body".equals(l.getTarget())).findFirst().orElseThrow().getId(), port);
        assertThat(blankBody)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "NO_CONTENT");
        assertThat((String) blankBody.get("advice")).contains("MQ Mock");
    }

    @Test
    void aMethodLogReplaysAsADryRunAgainstTheCurrentRulesAndWritesNothing() {
        Project project = project("REPLAYMETHOD");
        MethodMockRule rule = methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.demo.TradeService", "queryOrder", "CONTAINS", "1001",
                "{\"status\":\"PAID\"}", 0, true, null, null, null, true, null, null));

        logService.record(project.getId(), "default", "METHOD", "com.demo.TradeService#queryOrder",
                true, rule.getId(), rule.getMethodName(), null,
                "args=[\"order-1001\"]", null, "[\"order-1001\"]", "{\"status\":\"PAID\"}", 2L);

        Map<String, Object> row = logReplayService.replay(project.getId(),
                logs(project.getId(), "METHOD").get(0).getId(), port);

        assertThat(row)
                .containsEntry("replayable", true)
                .containsEntry("kind", "METHOD")
                .containsEntry("mode", "DRY_RUN")
                .containsEntry("wouldMatch", true)
                .containsEntry("matchedRuleId", rule.getId())
                .containsEntry("className", "com.demo.TradeService")
                .containsEntry("methodName", "queryOrder")
                .containsEntry("totalCandidates", 1);
        assertThat((String) row.get("returnJson")).contains("PAID");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) row.get("candidates");
        assertThat(candidates).hasSize(1);
        assertThat(candidates.get(0))
                .containsEntry("matched", true)
                .containsEntry("ruleId", rule.getId());
        assertThat((String) row.get("note")).contains("推演").contains("不产生新日志");
        // A dry run must never pollute the evidence trail.
        assertThat(logs(project.getId(), "METHOD")).hasSize(1);

        methodRuleService.setState(rule.getId(), false, null, null);
        Map<String, Object> afterDisable = logReplayService.replay(project.getId(),
                logs(project.getId(), "METHOD").get(0).getId(), port);

        assertThat(afterDisable)
                .containsEntry("wouldMatch", false)
                .containsEntry("missReason", "NO_MATCH_NOW");
        assertThat((String) afterDisable.get("hint")).contains("该类名/方法名有规则");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> disabled = (List<Map<String, Object>>) afterDisable.get("candidates");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> failures = (List<Map<String, Object>>) disabled.get(0).get("failedConditions");
        assertThat(failures).hasSize(1);
        assertThat((String) failures.get(0).get("message")).isEqualTo("规则已停用，不参与匹配");
        assertThat(logs(project.getId(), "METHOD")).hasSize(1);
    }

    @Test
    void untargetableRecordsRefuseWithReasonsInsteadOfFailures() {
        Project project = project("REPLAYREFUSE");
        logService.record(project.getId(), "default", "CACHE", "redis get order:1001", true, null, null,
                null, "key=order:1001", null, null, "hit", 1L);
        logService.record(project.getId(), "default", "METHOD", "no-signature-here", true, null, null,
                null, "args=[]", null, "[]", "{}", 1L);

        Map<String, Object> cache = logReplayService.replay(project.getId(),
                logs(project.getId(), "CACHE").get(0).getId(), port);
        assertThat(cache)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "CACHE_UNKNOWN_TARGET");
        assertThat((String) cache.get("advice")).contains("缓存 Mock");

        Map<String, Object> noSignature = logReplayService.replay(project.getId(),
                logs(project.getId(), "METHOD").get(0).getId(), port);
        assertThat(noSignature)
                .containsEntry("replayable", false)
                .containsEntry("reasonCode", "NO_SIGNATURE");
        assertThat((String) noSignature.get("advice")).contains("方法 Mock");
    }

    @Test
    void theBatchEndpointMixesReplayedAndRefusedRowsAndEnforcesTheLimits() throws Exception {
        Project project = project("REPLAYBATCH");
        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("orders.batch", null));
        mqService.createRule(topic.getId(), new MqRuleRequest("reply-b", "CONTAINS", "b",
                "{\"acked\":true}", 0, true, null, true, null));
        mqService.publish(topic.getId(), new PublishRequest("{\"tag\":\"b\"}", null), "default");
        Long mqLogId = logs(project.getId(), "MQ").get(0).getId();
        logService.record(project.getId(), "default", "CACHE", "redis get k", true, null, null,
                null, "key=k", null, null, "hit", 1L);
        Long cacheLogId = logs(project.getId(), "CACHE").get(0).getId();

        String body = mockMvc.perform(post("/api/projects/" + project.getId() + "/logs/replay")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("logIds", List.of(mqLogId, cacheLogId, 987_654_321L)))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        JsonNode response = JSON.readTree(body);

        assertThat(response.get("replayed").asInt()).isEqualTo(1);
        assertThat(response.get("refused").asInt()).isEqualTo(2);
        assertThat(response.get("results")).hasSize(3);
        assertThat(response.get("results").get(0).get("replayable").asBoolean()).isTrue();
        assertThat(response.get("results").get(0).get("kind").asText()).isEqualTo("MQ");
        assertThat(response.get("results").get(1).get("reasonCode").asText()).isEqualTo("CACHE_UNKNOWN_TARGET");
        // 不存在 / 无权限的 id 只影响自己那一行，批次继续。
        assertThat(response.get("results").get(2).get("reasonCode").asText()).isEqualTo("LOG_NOT_VISIBLE");
        assertThat(response.get("results").get(2).get("logId").asLong()).isEqualTo(987_654_321L);

        mockMvc.perform(post("/api/projects/" + project.getId() + "/logs/replay")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("请选择至少一条日志")));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/logs/replay")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"logIds\":" + JSON.writeValueAsString(
                                java.util.stream.LongStream.rangeClosed(1, 51).boxed().toList()) + "}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("单次最多重放 50 条日志")));
    }

    // ---------------------------------------------------------------- helpers

    private List<InvocationLog> logs(Long projectId, String type) {
        return logService.query(projectId, type, null, null, null, 0, 50).getContent();
    }

    private HttpURLConnection open(String method, String path) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + path)
                .toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(65_000);
        connection.setRequestProperty("X-Mock-Env", "default");
        return connection;
    }

    /** Drain whatever body arrives; a fault replay may legitimately break mid-stream. */
    private void readQuietly(HttpURLConnection connection) throws IOException {
        InputStream stream = connection.getResponseCode() >= 400
                ? connection.getErrorStream() : connection.getInputStream();
        if (stream == null) {
            return;
        }
        try (InputStream in = stream) {
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) != -1) {
                sink.write(chunk, 0, read);
            }
        } catch (IOException expectedForFaults) {
            // body promised but truncated: exactly the fault behaviour under test
        }
    }

    private HttpRuleRequest rule(String name, String path, int statusCode, String body,
                                 int delayMs, FaultInjection fault) {
        return new HttpRuleRequest(name, path, "ANY", null, null, "NONE", null, statusCode,
                "application/json", body, null, delayMs, 0, true, null, null, true,
                null, null, null, null, null, fault);
    }

    private Project project(String code) {
        return projectService.create(new ProjectRequest(code + System.nanoTime(), "replay test", null));
    }
}
