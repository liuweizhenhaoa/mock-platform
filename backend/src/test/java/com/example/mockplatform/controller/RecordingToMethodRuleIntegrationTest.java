package com.example.mockplatform.controller;

import com.example.mockplatform.dto.AgentRecordingItem;
import com.example.mockplatform.dto.AgentRecordingUpload;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.service.MethodRuleService;
import com.example.mockplatform.service.ProjectService;
import com.example.mockplatform.service.RecordingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 录制转方法级规则（R40）：预检零写入、录制归属校验、响应体可用性（跳过/空/非 JSON）拒绝、
 * 冲突提示与 409、提交生成 source=RECORDING 停用草稿、幂等键回放与指纹冲突、非法幂等键 400。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:rec2method;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.recording.max-body-bytes=65536"
})
@AutoConfigureMockMvc
class RecordingToMethodRuleIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private RecordingService recordingService;
    @Autowired
    private MethodMockRuleRepository methodRuleRepository;
    @Autowired
    private MethodRuleService methodRuleService;

    @Test
    void previewReturnsDraftWithoutWriting() throws Exception {
        Fixture f = fixture("r2mprev");
        ingest(f, item("GET", "/orders/A1", 200, "application/json", "{\"orderNo\":\"A1\"}", now(0)));
        long recordingId = recordingService.list(f.project(), f.env()).get(0).getId();

        mockMvc.perform(toMethodRule("/preview", f, recordingId, body(f.env().getId(),
                        "com.demo.OrderService", "queryOrder", "NONE", null, null, null, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dryRun").value(true))
                .andExpect(jsonPath("$.environmentCode").value("dev"))
                .andExpect(jsonPath("$.recording.path").value("/orders/A1"))
                .andExpect(jsonPath("$.recording.responseStatus").value(200))
                .andExpect(jsonPath("$.draft.className").value("com.demo.OrderService"))
                .andExpect(jsonPath("$.draft.methodName").value("queryOrder"))
                .andExpect(jsonPath("$.draft.enabled").value(false))
                .andExpect(jsonPath("$.draft.source").value("RECORDING"))
                .andExpect(jsonPath("$.draft.returnJsonChars").value(16))
                .andExpect(jsonPath("$.conflict.conflict").value(false));

        assertThat(methodRuleRepository.findAll().stream()
                .noneMatch(r -> f.project().getId().equals(r.getProjectId()))).isTrue();
    }

    @Test
    void previewRejectsWrongEnvAndProductionAndBadBody() throws Exception {
        Fixture f = fixture("r2mguard");
        ingest(f, item("GET", "/x", 200, "application/json", "{\"a\":1}", now(0)));
        Environment prod = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("prodrun", "prodrun env", null, true));

        // 生产环境：预检即拒绝
        long anyId = recordingService.list(f.project(), f.env()).get(0).getId();
        mockMvc.perform(toMethodRule("/preview", f, anyId, body(prod.getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("生产环境禁止")));

        // 录制不存在：控制器 require 先抛 404
        mockMvc.perform(toMethodRule("/preview", f, 999_999, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, null)))
                .andExpect(status().isNotFound());

        // 录制属于同项目另一环境：服务层归属校验 400
        Environment env2 = projectService.createEnvironment(f.project().getId(),
                new EnvironmentRequest("dev2", "dev2 env", null, false));
        recordingService.ingest(f.project(), env2, new AgentRecordingUpload(
                f.project().getCode(), "dev2", "agent-1", List.of(
                item("GET", "/elsewhere", 200, "application/json", "{\"b\":2}", now(0)))));
        long foreignId = recordingService.list(f.project(), env2).get(0).getId();
        mockMvc.perform(toMethodRule("/preview", f, foreignId, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不属于")));

        // responseSkipped：没有响应体
        AgentRecordingItem skipped = new AgentRecordingItem("GET", "/skipped", null, null, null, null,
                Boolean.FALSE, Boolean.FALSE, 200, null, null,
                Boolean.FALSE, Boolean.TRUE, "application/json", 12L, now(0).toString());
        ingest(f, skipped);
        long skippedId = recordingService.list(f.project(), f.env())
                .stream().filter(r -> "/skipped".equals(r.getPath())).findFirst().orElseThrow().getId();
        mockMvc.perform(toMethodRule("/preview", f, skippedId, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("没有可用响应体")));

        // 非 JSON 响应体
        ingest(f, item("GET", "/plain", 200, "text/plain", "not json", now(0)));
        long plainId = recordingService.list(f.project(), f.env()).stream()
                .filter(r -> "/plain".equals(r.getPath())).findFirst().orElseThrow().getId();
        mockMvc.perform(toMethodRule("/preview", f, plainId, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不是合法 JSON")));
    }

    @Test
    void previewReportsConflictWithExistingRule() throws Exception {
        Fixture f = fixture("r2mconf");
        ingest(f, item("GET", "/orders/A1", 200, "application/json", "{\"orderNo\":\"A1\"}", now(0)));
        methodRuleService.create(f.project().getId(), new com.example.mockplatform.dto.MethodRuleRequest(
                "com.demo.OrderService", "queryOrder", "NONE", null, "{\"seed\":1}", 0, true,
                f.env().getId(), true, null, true, null, null));

        long recId = recordingService.list(f.project(), f.env()).get(0).getId();
        mockMvc.perform(toMethodRule("/preview", f, recId, body(f.env().getId(),
                        "COM.DEMO.ORDERSERVICE", "QUERYORDER", "NONE", null, null, null, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.conflict.conflict").value(true))
                .andExpect(jsonPath("$.conflict.existingRuleId").isNumber())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("同目标")));
    }

    @Test
    void commitCreatesDisabledRecordingDraftWithArgsAndParams() throws Exception {
        Fixture f = fixture("r2mcommit");
        ingest(f, item("GET", "/orders/A1", 200, "application/json", "{\"orderNo\":\"A1\"}", now(0)));
        long recordingId = recordingService.list(f.project(), f.env()).get(0).getId();

        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.OrderService", "queryOrder", "EQUALS", "A1", "java.lang.String", 7, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ruleId").isNumber())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.validationStatus").value("UNVERIFIED"))
                .andExpect(jsonPath("$.source").value("RECORDING"))
                .andExpect(jsonPath("$.argMatchType").value("EQUALS"))
                .andExpect(jsonPath("$.argMatchValue").value("A1"))
                .andExpect(jsonPath("$.paramTypes").value("java.lang.String"))
                .andExpect(jsonPath("$.priority").value(7))
                .andExpect(jsonPath("$.idempotentReplay").doesNotExist());

        MethodMockRule rule = methodRuleRepository.findAll().stream()
                .filter(r -> "com.demo.OrderService".equals(r.getClassName())).findFirst().orElseThrow();
        assertThat(rule.isEnabled()).isFalse();
        assertThat(rule.getSource()).isEqualTo("RECORDING");
        assertThat(rule.getReturnJson()).isEqualTo("{\"orderNo\":\"A1\"}");
        assertThat(rule.getEnvironmentId()).isEqualTo(f.env().getId());
    }

    @Test
    void commitRejectsConflictWith409() throws Exception {
        Fixture f = fixture("r2m409");
        ingest(f, item("GET", "/orders/A1", 200, "application/json", "{\"orderNo\":\"A1\"}", now(0)));
        long recordingId = recordingService.list(f.project(), f.env()).get(0).getId();
        MethodMockRule seed = methodRuleService.create(f.project().getId(),
                new com.example.mockplatform.dto.MethodRuleRequest(
                        "com.demo.OrderService", "queryOrder", "NONE", null, "{\"seed\":1}", 0, true,
                        f.env().getId(), true, null, true, null, null));
        seed.setCreatedBy("someone-else");
        methodRuleRepository.save(seed);

        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.OrderService", "queryOrder", "NONE", null, null, null, null)))
                .andExpect(status().isConflict());
    }

    @Test
    void commitIdempotencyReplaysAndConflictsOnFingerprintChange() throws Exception {
        Fixture f = fixture("r2midem");
        ingest(f, item("GET", "/orders/A1", 200, "application/json", "{\"orderNo\":\"A1\"}", now(0)));
        long recordingId = recordingService.list(f.project(), f.env()).get(0).getId();

        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, "key-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(false))
                .andExpect(jsonPath("$.idempotencyKey").value("key-1"));

        // 同键同指纹：回放，不重复生成
        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.Svc", "m", "NONE", null, null, null, "key-1")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.idempotentReplay").value(true))
                .andExpect(jsonPath("$.ruleId").isNumber());
        assertThat(methodRuleRepository.findAll().stream()
                .filter(r -> "com.demo.Svc".equals(r.getClassName())).count()).isEqualTo(1);

        // 同键不同指纹：409
        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.Svc", "other", "NONE", null, null, null, "key-1")))
                .andExpect(status().isConflict());

        // 非法幂等键：400
        mockMvc.perform(toMethodRule("", f, recordingId, body(f.env().getId(),
                        "com.demo.Svc", "m2", "NONE", null, null, null, "bad key!")))
                .andExpect(status().isBadRequest());
    }

    // ------------------------------------------------------------------ helpers

    private String body(Long envId, String className, String methodName, String argMatchType,
                        String argMatchValue, String paramTypes, Integer priority, String idempotencyKey) {
        List<String> parts = new java.util.ArrayList<>();
        parts.add("\"environmentId\":" + envId);
        parts.add("\"className\":\"" + className + "\"");
        parts.add("\"methodName\":\"" + methodName + "\"");
        parts.add("\"argMatchType\":\"" + argMatchType + "\"");
        if (argMatchValue != null) parts.add("\"argMatchValue\":\"" + argMatchValue + "\"");
        if (paramTypes != null) parts.add("\"paramTypes\":\"" + paramTypes + "\"");
        if (priority != null) parts.add("\"priority\":" + priority);
        if (idempotencyKey != null) parts.add("\"idempotencyKey\":\"" + idempotencyKey + "\"");
        return "{" + String.join(",", parts) + "}";
    }

    private RequestBuilder toMethodRule(String suffix, Fixture f, long recordingId, String payload) {
        return post("/api/projects/{pid}/recordings/{rid}/method-rule" + suffix,
                        f.project().getId(), recordingId)
                .header("Host", "localhost")
                .contentType("application/json")
                .content(payload);
    }

    private Fixture fixture(String code) {
        Project project = projectService.create(new ProjectRequest(
                code + System.nanoTime() % 1_000_000L, code + " test", null));
        Environment env = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "dev env", null, false));
        return new Fixture(project, env);
    }

    private AgentRecordingItem item(String method, String path, Integer status, String contentType,
                                    String body, Instant recordedAt) {
        return new AgentRecordingItem(method, path, null, null, null, null,
                Boolean.FALSE, Boolean.FALSE, status, null, body,
                Boolean.FALSE, Boolean.FALSE, contentType, 12L, recordedAt.toString());
    }

    private void ingest(Fixture f, AgentRecordingItem... items) {
        recordingService.ingest(f.project(), f.env(), new AgentRecordingUpload(
                f.project().getCode(), f.env().getCode(), "agent-1", List.of(items)));
    }

    private Instant now(long shiftSeconds) {
        return Instant.now().plusSeconds(shiftSeconds);
    }

    private record Fixture(Project project, Environment env) {
    }
}
