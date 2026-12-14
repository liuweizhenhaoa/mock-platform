package com.example.mockplatform.service;

import com.example.mockplatform.dto.CacheSetRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Production environments must be enforced on both sides: every write path rejects mock rules and
 * the agent endpoints deliver an empty set plus {@code X-Mock-Allowed: false}.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:prodguard;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class ProductionMockGuardIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private MqService mqService;
    @Autowired
    private CacheService cacheService;
    @Autowired
    private PortabilityService portabilityService;
    @Autowired
    private MockMvc mockMvc;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void productionRejectsHttpMethodMqAndCacheWrites() {
        Project project = project("PRODWRITE");
        Environment production = productionEnvironment(project);

        assertThatThrownBy(() -> httpRuleService.create(project.getId(),
                httpRule("prod http", "/prod", production.getId(), null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境禁止");

        assertThatThrownBy(() -> methodRuleService.create(project.getId(),
                methodRule(production.getId())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境禁止");

        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("prod-orders", null));
        assertThatThrownBy(() -> mqService.createRule(topic.getId(),
                new MqRuleRequest("prod mq", "ANY", null, "{}", 0, true, null, true,
                        production.getId())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境禁止");

        assertThatThrownBy(() -> cacheService.set(project.getId(),
                new CacheSetRequest("prod-key", "value", 60), production.getCode()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境禁止");
    }

    @Test
    void productionRejectsAStatefulSequenceButStillAllowsClearingIt() {
        Project project = project("PRODSEQ");
        Environment dev = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development", null, false));
        HttpMockRule rule = httpRuleService.create(project.getId(),
                httpRuleWithSequence("seq", "/seq", dev.getId(), true, sequence()));
        projectService.updateEnvironment(dev.getId(),
                new EnvironmentUpdateRequest("Development", null, true));

        assertThatThrownBy(() -> httpRuleService.update(rule.getId(),
                httpRuleWithSequence("seq", "/seq", dev.getId(), false, sequence())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("配置响应序列");

        // Disabling the rule and clearing the sequence is the supported cleanup path.
        HttpMockRule cleaned = httpRuleService.update(rule.getId(),
                httpRuleWithSequence("seq", "/seq", dev.getId(), false, null));
        assertThat(cleaned.isEnabled()).isFalse();
        assertThat(cleaned.getResponseSequence()).isNull();
    }

    @Test
    void enablingARuleAfterItsEnvironmentBecomesProductionIsRejected() {
        Project project = project("PRODREVIVE");
        Environment dev = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development", null, false));
        HttpMockRule existing = httpRuleService.create(project.getId(),
                httpRule("dev http", "/dev", dev.getId(), null));

        projectService.updateEnvironment(dev.getId(),
                new EnvironmentUpdateRequest("Development", null, true));

        assertThatThrownBy(() -> httpRuleService.setState(existing.getId(), true, null, "revive"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境禁止");
    }

    @Test
    void importBoundForAProductionEnvironmentIsRejectedAsAWhole() {
        String code = "PRODIMPORT" + System.nanoTime();
        String json = """
                {
                  "schemaVersion": 2,
                  "exportedAt": "2026-01-01T00:00:00Z",
                  "platformVersion": "1.0.0",
                  "project": {
                    "code": "%s",
                    "name": "prod import",
                    "description": null,
                    "environments": [
                      {"code": "prod", "name": "Production", "description": null,
                       "isDefault": true, "production": true}
                    ],
                    "httpRules": [
                      {"environment": "prod", "name": "blocked", "path": "/blocked",
                       "method": "GET", "statusCode": 200, "contentType": "application/json",
                       "responseBody": "{}", "delayMs": 0, "priority": 0, "enabled": true}
                    ],
                    "methodRules": [],
                    "mqTopics": []
                  }
                }
                """.formatted(code);

        authenticateAsAdmin();
        assertThatThrownBy(() -> portabilityService.execute(
                json.getBytes(StandardCharsets.UTF_8), "copy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("禁止导入 Mock 规则");
    }

    @Test
    void agentEndpointsReturnEmptyRulesAndTheProductionVerdict() throws Exception {
        Project project = project("PRODAGENT");
        // A rule can legitimately exist before its environment turns production; it must then
        // disappear from the agent feed without being deleted from the administration UI.
        Environment production = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("prod", "Production", null, false));
        httpRuleService.create(project.getId(), httpRule("legacy", "/legacy", production.getId(), "api.example.com"));
        projectService.updateEnvironment(production.getId(),
                new EnvironmentUpdateRequest("Production", null, true));

        mockMvc.perform(get("/api/agent/rules")
                        .header("Host", "localhost")
                        .param("projectCode", project.getCode())
                        .param("environment", production.getCode()))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Allowed", "false"))
                .andExpect(header().string("X-Mock-Reason", ProductionGuard.REASON))
                .andExpect(jsonPath("$.length()").value(0));

        mockMvc.perform(get("/api/agent/http-rules")
                        .header("Host", "localhost")
                        .param("projectCode", project.getCode())
                        .param("environment", production.getCode()))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Allowed", "false"))
                .andExpect(header().string("X-Mock-Reason", ProductionGuard.REASON))
                .andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void directMockEntryIsForbiddenInProduction() throws Exception {
        Project project = project("PRODENTRY");
        Environment production = productionEnvironment(project);

        mockMvc.perform(get("/mock/" + project.getCode() + "/anything")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", production.getCode()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.matched").value(false))
                .andExpect(jsonPath("$.mockAllowed").value(false))
                .andExpect(jsonPath("$.reason").value(ProductionGuard.REASON))
                .andExpect(jsonPath("$.message").value(
                        "生产环境禁止 Mock（环境 " + production.getCode() + "）"));
    }

    @Test
    void nonProductionEnvironmentsAreUnaffected() throws Exception {
        Project project = project("PRODOK");
        Environment dev = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development", null, false));

        HttpMockRule rule = httpRuleService.create(project.getId(),
                httpRule("dev http", "/dev-ok", dev.getId(), "api.example.com"));
        assertThat(rule.isEnabled()).isTrue();

        mockMvc.perform(get("/api/agent/http-rules")
                        .header("Host", "localhost")
                        .param("projectCode", project.getCode())
                        .param("environment", dev.getCode()))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Allowed", "true"))
                .andExpect(jsonPath("$.length()").value(1));
    }

    private Environment productionEnvironment(Project project) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("prod", "Production", null, true));
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest httpRule(String name, String path, Long environmentId,
                                     String targetHost) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{}", null, 0, 0, true, environmentId, null, true,
                null, targetHost);
    }

    private HttpRuleRequest httpRuleWithSequence(String name, String path, Long environmentId,
                                                 boolean enabled, ResponseSequence sequence) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{}", null, 0, 0, enabled, environmentId, null, true,
                null, null, null, sequence);
    }

    private ResponseSequence sequence() {
        return new ResponseSequence(ResponseSequence.MODE_LAST, List.of(
                new ResponseStep(202, "application/json", "{\"state\":\"processing\"}", null, 0),
                new ResponseStep(200, "application/json", "{\"state\":\"done\"}", null, null)));
    }

    private MethodRuleRequest methodRule(Long environmentId) {
        return new MethodRuleRequest("com.example.ProdGuard", "run", "NONE", null, "{}", 0,
                true, environmentId, null, null, true, null, null);
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
}
