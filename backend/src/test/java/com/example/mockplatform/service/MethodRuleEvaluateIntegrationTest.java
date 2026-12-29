package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * R16 method-rule 试推演 entry: the rules workbench answers "would this call hit right now, and
 * why not" through the shared dry-run engine, with no recorded log required. The response row must
 * stay shape-compatible with the log-replay METHOD row (kind/mode/wouldMatch/candidates/note) so
 * the console renders both through one describer, and the endpoint must never write a log.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:method-evaluate;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class MethodRuleEvaluateIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private LogService logService;

    @Test
    void aSavedRuleAnswersWouldMatchWithoutWritingAnyLog() throws Exception {
        Project project = project("EVALHIT");
        MethodRuleRequest spec = new MethodRuleRequest("com.demo.TradeService", "queryOrder",
                "CONTAINS", "1001", "{\"status\":\"PAID\"}", 0, true, null, null, null, true, null, null);
        var rule = methodRuleService.create(project.getId(), spec);

        String body = mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.TradeService",
                                "methodName", "queryOrder",
                                "args", "[\"order-1001\"]"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayable").value(true))
                .andExpect(jsonPath("$.kind").value("METHOD"))
                .andExpect(jsonPath("$.mode").value("DRY_RUN"))
                .andExpect(jsonPath("$.wouldMatch").value(true))
                .andExpect(jsonPath("$.matchedRuleId").value(rule.getId()))
                .andExpect(jsonPath("$.returnJson").value(containsString("PAID")))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        Map<String, Object> row = JSON.readValue(body, Map.class);
        // 与日志页「重新推演」同形，前端共用 describeReplayRow。
        assertThat(row)
                .containsEntry("target", "com.demo.TradeService#queryOrder")
                .containsEntry("environment", "default")
                .containsEntry("type", "METHOD")
                .containsEntry("totalCandidates", 1);
        assertThat((String) row.get("matchedRuleName")).contains("queryOrder").contains("CONTAINS");
        assertThat((String) row.get("note")).contains("不产生调用日志");
        assertThat(row.get("replayedAt")).isNotNull();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) row.get("candidates");
        assertThat(candidates).hasSize(1);
        assertThat(candidates.get(0)).containsEntry("matched", true);
        // JSON 回读会把 Long 变 Integer，ruleId 一律按数值比较。
        assertThat(((Number) candidates.get(0).get("ruleId")).longValue()).isEqualTo(rule.getId());
        assertThat(logs(project.getId(), "METHOD")).isEmpty();
    }

    @Test
    void disabledAndArgMismatchRulesExplainedThroughCandidatesInPriorityOrder() throws Exception {
        Project project = project("EVALMISS");
        var vip = methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.demo.UserService", "balance", "CONTAINS", "vip",
                "{\"level\":\"vip\"}", 1, true, null, null, null, true, null, null));
        var frozen = methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.demo.UserService", "balance", "EQUALS", "frozen",
                "{\"level\":\"frozen\"}", 5, false, null, null, null, true, null, null));

        String body = mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.UserService",
                                "methodName", "balance",
                                "args", "[\"plain-user\"]"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wouldMatch").value(false))
                .andExpect(jsonPath("$.missReason").value("NO_MATCH_NOW"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);

        Map<String, Object> row = JSON.readValue(body, Map.class);
        assertThat((String) row.get("hint")).contains("该类名/方法名有规则");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) row.get("candidates");
        // 候选顺序与代理一致：priority 倒序、id 升序（frozen #5 在前）。
        assertThat(candidates).hasSize(2);
        assertThat(((Number) candidates.get(0).get("ruleId")).longValue()).isEqualTo(frozen.getId());
        assertThat((String) firstFailure(candidates.get(0)).get("message")).isEqualTo("规则已停用，不参与匹配");
        assertThat(((Number) candidates.get(1).get("ruleId")).longValue()).isEqualTo(vip.getId());
        assertThat((String) firstFailure(candidates.get(1)).get("message")).contains("参数条件未满足");
        assertThat(logs(project.getId(), "METHOD")).isEmpty();
    }

    @Test
    void anEnvironmentWithoutMatchingRulesSaysSoPlainly() throws Exception {
        Project project = project("EVALNORULE");

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.Empty",
                                "methodName", "ping"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.wouldMatch").value(false))
                .andExpect(jsonPath("$.missReason").value("NO_RULE"))
                .andExpect(jsonPath("$.totalCandidates").value(0))
                .andExpect(jsonPath("$.hint").value("当前环境没有匹配该类名/方法名的规则"));
    }

    @Test
    void theEnvironmentParameterScopesTheEvaluationAndUnknownCodesFail() throws Exception {
        Project project = project("EVALENV");
        methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.demo.OrderService", "create", "NONE", null,
                "{\"created\":true}", 0, true, null, null, null, true, null, null));
        Environment staging = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("staging", "预发", null, null));

        // 规则只在 default：staging 推演必须落空，default 依旧命中——入口不能悄悄跨环境。
        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.OrderService",
                                "methodName", "create",
                                "args", "[]",
                                "environment", "staging"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("staging"))
                .andExpect(jsonPath("$.wouldMatch").value(false))
                .andExpect(jsonPath("$.missReason").value("NO_RULE"));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.OrderService",
                                "methodName", "create",
                                "args", "[]"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environment").value("default"))
                .andExpect(jsonPath("$.wouldMatch").value(true));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.OrderService",
                                "methodName", "create",
                                "environment", "nope"))))
                .andExpect(status().isNotFound());
        assertThat(staging.getId()).isNotNull();
    }

    @Test
    void blankTargetsAndOversizedArgsAreRefusedBeforeEvaluation() throws Exception {
        Project project = project("EVALBAD");

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "  ",
                                "methodName", "create"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("类名不能为空")));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.OrderService",
                                "methodName", "  "))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("方法名不能为空")));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/method-rules/evaluate")
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of(
                                "className", "com.demo.OrderService",
                                "methodName", "create",
                                "args", "x".repeat(20_001)))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("参数文本最长 20000 字符")));
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> firstFailure(Map<String, Object> candidate) {
        List<Map<String, Object>> failures = (List<Map<String, Object>>) candidate.get("failedConditions");
        assertThat(failures).isNotEmpty();
        return failures.get(0);
    }

    private List<?> logs(Long projectId, String type) {
        return logService.query(projectId, type, null, null, null, 0, 50).getContent();
    }

    private Project project(String code) {
        return projectService.create(new ProjectRequest(code + System.nanoTime(), "evaluate test", null));
    }
}
