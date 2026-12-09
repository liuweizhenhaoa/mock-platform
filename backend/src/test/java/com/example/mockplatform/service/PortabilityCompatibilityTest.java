package com.example.mockplatform.service;

import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportPreview;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B5: schemaVersion 2 exports source-IP/agent targeting, while packs written before the upgrade
 * (schemaVersion 1) still import with those fields empty.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:portability;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class PortabilityCompatibilityTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private PortabilityService portabilityService;
    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void legacySchemaVersionOnePackStillImports() throws Exception {
        String code = "V1PACK" + System.nanoTime();
        String json = """
                {
                  "schemaVersion": 1,
                  "exportedAt": "2024-01-01T00:00:00Z",
                  "platformVersion": "1.0.0",
                  "project": {
                    "code": "%s",
                    "name": "legacy pack",
                    "description": null,
                    "environments": [
                      {"code": "default", "name": "默认环境", "description": "legacy", "isDefault": true}
                    ],
                    "httpRules": [
                      {"environment": "default", "name": "legacy http", "path": "/legacy",
                       "method": "GET", "statusCode": 200, "contentType": "application/json",
                       "responseBody": "{}", "delayMs": 0, "priority": 0, "enabled": true}
                    ],
                    "methodRules": [
                      {"environment": "default", "className": "com.example.Legacy",
                       "methodName": "run", "argMatchType": "NONE", "returnJson": "1",
                       "priority": 0, "enabled": true}
                    ],
                    "mqTopics": []
                  }
                }
                """.formatted(code);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

        assertThat(portabilityService.dryRun(bytes).schemaVersion()).isEqualTo("1");

        authenticateAsAdmin();
        ImportResult result = portabilityService.execute(bytes, "copy");

        assertThat(result.notes()).anyMatch(note -> note.contains("兼容模式"));
        ExportBundle exported = portabilityService.export(result.projectId());
        assertThat(exported.schemaVersion()).isEqualTo(2);
        assertThat(exported.project().httpRules()).hasSize(1);
        assertThat(exported.project().httpRules().get(0).sourceIps()).isNull();
        assertThat(exported.project().methodRules()).hasSize(1);
        assertThat(exported.project().methodRules().get(0).targetIps()).isNull();
        assertThat(exported.project().methodRules().get(0).targetAgentIds()).isNull();
    }

    @Test
    void schemaVersionTwoExportRoundTripsTheTargetingFields() throws Exception {
        Project project = project("V2PACK");
        httpRuleService.create(project.getId(), new HttpRuleRequest("targeted http", "/targeted",
                "GET", null, null, "NONE", null, 200, "application/json", "{}", null,
                0, 0, true, null, null, true, "127.0.0.2, 10.0.0.0/8", null));
        methodRuleService.create(project.getId(), new MethodRuleRequest("com.example.Target",
                "run", "NONE", null, "\"ok\"", 0, true, null, null, null, true,
                "192.168.0.0/16", "agent-a, agent-b"));

        ExportBundle bundle = portabilityService.export(project.getId());
        assertThat(bundle.schemaVersion()).isEqualTo(2);
        assertThat(bundle.project().httpRules().get(0).sourceIps())
                .isEqualTo("127.0.0.2,10.0.0.0/8");
        assertThat(bundle.project().methodRules().get(0).targetIps())
                .isEqualTo("192.168.0.0/16");
        assertThat(bundle.project().methodRules().get(0).targetAgentIds())
                .isEqualTo("agent-a,agent-b");

        // Re-import the exported copy and confirm the targeting fields survive the round trip.
        String copyCode = project.getCode() + System.nanoTime();
        byte[] rewritten = objectMapper.writeValueAsBytes(new ExportBundle(bundle.schemaVersion(),
                bundle.exportedAt(), bundle.platformVersion(), new ExportBundle.ProjectData(
                copyCode, bundle.project().name(), bundle.project().description(),
                bundle.project().environments(), bundle.project().httpRules(),
                bundle.project().methodRules(), bundle.project().mqTopics())));
        authenticateAsAdmin();
        ImportResult result = portabilityService.execute(rewritten, "copy");

        ExportBundle reExported = portabilityService.export(result.projectId());
        assertThat(reExported.project().httpRules().get(0).sourceIps())
                .isEqualTo("127.0.0.2,10.0.0.0/8");
        assertThat(reExported.project().methodRules().get(0).targetIps())
                .isEqualTo("192.168.0.0/16");
        assertThat(reExported.project().methodRules().get(0).targetAgentIds())
                .isEqualTo("agent-a,agent-b");
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }
}
