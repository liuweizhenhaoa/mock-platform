package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentAnnotation;
import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportPreview;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectCloneRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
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
    private AnnotationRuleService annotationRuleService;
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

    @Test
    void faultInjectionSurvivesExportAndReimport() throws Exception {
        Project project = project("FAULTPACK");
        httpRuleService.create(project.getId(), new HttpRuleRequest("faulty http", "/faulty",
                "GET", null, null, "NONE", null, 200, "application/json", "{}", null, 0, 0, true,
                null, null, true, null, null, null, null, null,
                new com.example.mockplatform.dto.FaultInjection("timeout", 9000)));
        httpRuleService.create(project.getId(), new HttpRuleRequest("plain http", "/plain",
                "GET", null, null, "NONE", null, 200, "application/json", "{}", null, 0, 0, true,
                null, null, true, null, null, null, null, null, null));

        ExportBundle bundle = portabilityService.export(project.getId());
        // 带故障的规则要把 mode/holdMs 写进包里，正常规则必须保持缺字段（不能凭空变成故障）。
        ExportBundle.HttpRuleData faulty = bundle.project().httpRules().stream()
                .filter(entry -> "/faulty".equals(entry.path())).findFirst().orElseThrow();
        assertThat(faulty.faultInjection()).isNotNull();
        assertThat(faulty.faultInjection().mode()).isEqualTo("timeout");
        assertThat(faulty.faultInjection().holdMs()).isEqualTo(9000);
        ExportBundle.HttpRuleData plain = bundle.project().httpRules().stream()
                .filter(entry -> "/plain".equals(entry.path())).findFirst().orElseThrow();
        assertThat(plain.faultInjection()).isNull();

        String copyCode = project.getCode() + System.nanoTime();
        byte[] rewritten = objectMapper.writeValueAsBytes(new ExportBundle(bundle.schemaVersion(),
                bundle.exportedAt(), bundle.platformVersion(), new ExportBundle.ProjectData(
                copyCode, bundle.project().name(), bundle.project().description(),
                bundle.project().environments(), bundle.project().httpRules(),
                bundle.project().methodRules(), bundle.project().mqTopics())));
        assertThat(portabilityService.dryRun(rewritten).canImport()).isTrue();
        authenticateAsAdmin();
        ImportResult result = portabilityService.execute(rewritten, "copy");

        List<HttpMockRule> imported = httpRuleService.list(result.projectId(), null);
        HttpMockRule importedFaulty = imported.stream()
                .filter(rule -> "/faulty".equals(rule.getPath())).findFirst().orElseThrow();
        assertThat(importedFaulty.getFaultInjection())
                .isEqualTo(new com.example.mockplatform.dto.FaultInjection("timeout", 9000));
        assertThat(imported.stream()
                .filter(rule -> "/plain".equals(rule.getPath())).findFirst().orElseThrow()
                .getFaultInjection()).isNull();
    }

    @Test
    void annotationProvenanceSurvivesCrossProjectImportAndProjectClone() throws Exception {
        Project source = project("ANNOTPACK");
        annotationRuleService.report(source, new AgentAnnotationReport(source.getCode(),
                "agent-42", "default", List.of(
                new AgentAnnotation("com.example.PayProbe", "quote",
                        "com.example.PayProbe#quote(java.lang.String)",
                        List.of("java.lang.String"), "java.lang.String", "\"quoted\""),
                new AgentAnnotation("com.example.PayProbe", "quote",
                        "com.example.PayProbe#quote(int)",
                        List.of("int"), "java.lang.String", "\"quoted-int\""))));
        List<MethodMockRule> sourceRules = methodRuleService.list(source.getId(), "default");
        assertThat(sourceRules).hasSize(2);
        assertThat(sourceRules).allMatch(rule ->
                AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                        && "agent-42".equals(rule.getAgentId())
                        && AnnotationRuleService.STATE_ACTIVE.equals(rule.getAnnotationState()));

        MethodMockRule stringOverload = sourceRules.stream()
                .filter(rule -> "java.lang.String".equals(rule.getParamTypes()))
                .findFirst().orElseThrow();
        methodRuleService.update(stringOverload.getId(), new MethodRuleRequest(
                stringOverload.getClassName(), stringOverload.getMethodName(),
                stringOverload.getArgMatchType(), stringOverload.getArgMatchValue(),
                stringOverload.getReturnJson(), stringOverload.getPriority(), true,
                stringOverload.getEnvironmentId(), true, null, true,
                stringOverload.getTargetIps(), stringOverload.getTargetAgentIds()));

        ExportBundle bundle = portabilityService.export(source.getId());
        assertThat(bundle.project().methodRules()).hasSize(2);
        ExportBundle.MethodRuleData exportedString = bundle.project().methodRules().stream()
                .filter(rule -> "java.lang.String".equals(rule.paramTypes()))
                .findFirst().orElseThrow();
        assertThat(exportedString.source()).isEqualTo(AnnotationRuleService.SOURCE_ANNOTATION);
        assertThat(exportedString.agentId()).isEqualTo("agent-42");
        assertThat(exportedString.annotationState()).isEqualTo(AnnotationRuleService.STATE_ACTIVE);
        assertThat(exportedString.annotationConfirmed()).isTrue();
        assertThat(exportedString.methodSignature())
                .isEqualTo("com.example.PayProbe#quote(java.lang.String)");
        assertThat(exportedString.returnType()).isEqualTo("java.lang.String");

        String copyCode = source.getCode() + System.nanoTime();
        byte[] rewritten = objectMapper.writeValueAsBytes(new ExportBundle(bundle.schemaVersion(),
                bundle.exportedAt(), bundle.platformVersion(), new ExportBundle.ProjectData(
                copyCode, bundle.project().name(), bundle.project().description(),
                bundle.project().environments(), bundle.project().httpRules(),
                bundle.project().methodRules(), bundle.project().mqTopics())));
        authenticateAsAdmin();
        ImportResult imported = portabilityService.execute(rewritten, "copy");

        List<MethodMockRule> importedRules = methodRuleService.list(imported.projectId(), "default");
        assertThat(importedRules).hasSize(2);
        assertThat(importedRules).allMatch(rule ->
                AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                        && "agent-42".equals(rule.getAgentId())
                        && AnnotationRuleService.STATE_ACTIVE.equals(rule.getAnnotationState())
                        && rule.getMethodSignature() != null
                        && "java.lang.String".equals(rule.getReturnType()));
        MethodMockRule importedString = importedRules.stream()
                .filter(rule -> "java.lang.String".equals(rule.getParamTypes()))
                .findFirst().orElseThrow();
        MethodMockRule importedInt = importedRules.stream()
                .filter(rule -> "int".equals(rule.getParamTypes()))
                .findFirst().orElseThrow();
        assertThat(importedString.getAnnotationConfirmed()).isTrue();
        assertThat(importedString.isEnabled()).isTrue();
        assertThat(importedInt.getAnnotationConfirmed()).isFalse();
        assertThat(importedInt.isEnabled()).isFalse();
        assertThat(importedInt.getMethodSignature()).isEqualTo("com.example.PayProbe#quote(int)");

        String importedKeyPrefix = "agent-42|" + imported.projectId() + "|";
        assertThat(importedRules).allMatch(rule ->
                rule.getAnnotationKey() != null && rule.getAnnotationKey().startsWith(importedKeyPrefix));
        assertThat(importedString.getAnnotationKey()).isNotEqualTo(importedInt.getAnnotationKey());
        assertThat(importedString.getAnnotationKey()).isNotEqualTo(exportedString.annotationKey());

        ExportBundle reExported = portabilityService.export(imported.projectId());
        assertThat(reExported.project().methodRules())
                .extracting(ExportBundle.MethodRuleData::paramTypes, ExportBundle.MethodRuleData::source,
                        ExportBundle.MethodRuleData::agentId, ExportBundle.MethodRuleData::annotationKey)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("java.lang.String",
                                AnnotationRuleService.SOURCE_ANNOTATION, "agent-42",
                                importedString.getAnnotationKey()),
                        org.assertj.core.groups.Tuple.tuple("int",
                                AnnotationRuleService.SOURCE_ANNOTATION, "agent-42",
                                importedInt.getAnnotationKey()));

        ImportResult cloned = portabilityService.cloneProject(source.getId(),
                new ProjectCloneRequest(null, null));
        List<MethodMockRule> clonedRules = methodRuleService.list(cloned.projectId(), "default");
        assertThat(clonedRules).hasSize(2);
        String clonedKeyPrefix = "agent-42|" + cloned.projectId() + "|";
        assertThat(clonedRules).allMatch(rule ->
                AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                        && "agent-42".equals(rule.getAgentId())
                        && !rule.isEnabled()
                        && rule.getAnnotationKey() != null
                        && rule.getAnnotationKey().startsWith(clonedKeyPrefix)
                        && ("java.lang.String".equals(rule.getParamTypes())
                        || "int".equals(rule.getParamTypes())));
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
