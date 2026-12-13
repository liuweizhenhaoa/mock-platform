package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RuleVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * G7: every HTTP hit must explain which rule version answered it — on the response header, in the
 * invocation log and after a rollback (rollback is a new version, not the old number).
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:rulever;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class RuleVersionHeaderIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private RuleVersionService versionService;
    @Autowired
    private RuleHistoryService ruleHistoryService;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void hitCarriesRuleVersionAndLogPinsTheSnapshot() throws Exception {
        Project project = project("VERHIT");
        HttpMockRule rule = httpRuleService.create(project.getId(),
                request("orders", "/orders", "{\"version\":1}"));

        ResponseEntity<byte[]> response = hit(project, "/orders");

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getHeaders().getFirst(HttpMockService.RULE_VERSION_HEADER))
                .isEqualTo("1");
        String traceId = response.getHeaders().getFirst("X-Mock-Trace-Id");
        assertThat(traceId).isNotBlank();

        RuleVersion current = versions(rule.getId()).get(0);
        InvocationLog log = logByTrace(project.getId(), traceId);
        assertThat(log.isMatched()).isTrue();
        assertThat(log.getRuleId()).isEqualTo(rule.getId());
        assertThat(log.getRuleVersion()).isEqualTo(current.getVersionNumber());
        assertThat(log.getRuleVersionId()).isEqualTo(current.getId());

        // The management API exposes both fields so a trace lookup needs no DB access.
        mockMvc.perform(get("/api/projects/{projectId}/logs", project.getId())
                        .header("Host", "127.0.0.1")
                        .param("traceId", traceId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].ruleVersion").value(current.getVersionNumber()))
                .andExpect(jsonPath("$.content[0].ruleVersionId").value(current.getId()));
    }

    @Test
    void missCarriesNoVersionAndLogsNoSnapshot() {
        Project project = project("VERMISS");
        httpRuleService.create(project.getId(), request("orders", "/orders", "{}"));

        ResponseEntity<byte[]> response = hit(project, "/unknown");

        assertThat(response.getStatusCode().value()).isEqualTo(404);
        assertThat(response.getHeaders().getFirst(HttpMockService.RULE_VERSION_HEADER)).isNull();
        String traceId = response.getHeaders().getFirst("X-Mock-Trace-Id");
        InvocationLog log = logByTrace(project.getId(), traceId);
        assertThat(log.isMatched()).isFalse();
        assertThat(log.getRuleVersion()).isNull();
        assertThat(log.getRuleVersionId()).isNull();
    }

    @Test
    void rollbackServesAndLogsTheNewVersionNumber() {
        Project project = project("VERROLL");
        HttpMockRule rule = httpRuleService.create(project.getId(),
                request("orders", "/orders", "{\"version\":1}"));
        RuleVersion first = versions(rule.getId()).get(0);

        httpRuleService.update(rule.getId(), request("orders", "/orders", "{\"version\":2}"));
        RuleVersion second = versions(rule.getId()).get(0);
        assertThat(second.getVersionNumber()).isEqualTo(2);
        ResponseEntity<byte[]> beforeRollback = hit(project, "/orders");
        assertThat(beforeRollback.getHeaders().getFirst(HttpMockService.RULE_VERSION_HEADER))
                .isEqualTo("2");

        var rolledBack = ruleHistoryService.rollback(
                project.getId(), HttpRuleService.RESOURCE_TYPE, rule.getId(), first.getId());
        RuleVersion latest = versions(rule.getId()).get(0);
        assertThat(latest.getVersionNumber()).isEqualTo(3);
        assertThat(rolledBack.get("newVersion")).isEqualTo(versionMetadata(latest));
        assertThat(new String(beforeRollback.getBody(), java.nio.charset.StandardCharsets.UTF_8))
                .contains("2");

        ResponseEntity<byte[]> afterRollback = hit(project, "/orders");
        assertThat(afterRollback.getHeaders().getFirst(HttpMockService.RULE_VERSION_HEADER))
                .isEqualTo("3");
        assertThat(new String(afterRollback.getBody(), java.nio.charset.StandardCharsets.UTF_8))
                .isEqualTo("{\"version\":1}");

        InvocationLog log = logByTrace(project.getId(),
                afterRollback.getHeaders().getFirst("X-Mock-Trace-Id"));
        assertThat(log.getRuleVersion()).isEqualTo(3);
        assertThat(log.getRuleVersionId()).isEqualTo(latest.getId());
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }

    private HttpRuleRequest request(String name, String path, String body) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", body, null, 0, 0, true, null, null, true, null, null);
    }

    private ResponseEntity<byte[]> hit(Project project, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "GET", "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        return httpMockService.handle(project.getCode(), request);
    }

    private java.util.List<RuleVersion> versions(Long ruleId) {
        return versionService.list(HttpRuleService.RESOURCE_TYPE, ruleId);
    }

    private InvocationLog logByTrace(Long projectId, String traceId) {
        return logService.query(projectId, "HTTP", null, null, traceId, 0, 20)
                .getContent().stream().findFirst().orElseThrow();
    }

    private java.util.Map<String, Object> versionMetadata(RuleVersion version) {
        java.util.Map<String, Object> entry = new java.util.LinkedHashMap<>();
        entry.put("id", version.getId());
        entry.put("versionNumber", version.getVersionNumber());
        entry.put("summary", version.getSummary());
        entry.put("actor", version.getActor());
        entry.put("createdAt", version.getCreatedAt());
        return entry;
    }
}
