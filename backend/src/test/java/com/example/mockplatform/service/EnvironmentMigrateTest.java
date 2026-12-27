package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.EnvironmentMigrateRequest;
import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ActivityEventRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Backlog #8: one-shot environment migration moves hand-made HTTP and method rules only, previews
 * by default, reports what deliberately stays behind, and refuses production targets.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:migratetest;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class EnvironmentMigrateTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private EnvironmentMigrateService migrateService;
    @Autowired
    private HttpMockRuleRepository httpRuleRepository;
    @Autowired
    private MethodMockRuleRepository methodRuleRepository;
    @Autowired
    private ActivityEventRepository activityEventRepository;

    @Test
    void dryRunPreviewsWithoutTouchingAnything() {
        Fixture f = fixture("MIGDRY");
        Map<String, Object> preview = migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("mig-new", null, true));
        assertThat(preview.get("dryRun")).isEqualTo(true);
        assertThat(preview.get("migratedHttp")).isEqualTo(1);
        assertThat(preview.get("migratedMethod")).isEqualTo(1);
        assertThat(preview.get("targetExists")).isEqualTo(false);
        assertThat(preview.get("targetCreated")).isEqualTo(false);
        assertThat(projectService.listEnvironments(f.project.getId()))
                .extracting(Environment::getCode).containsExactly("default");
        assertThat(migratableHttp(f).getEnvironmentId()).isEqualTo(f.source.getId());
        assertThat(manualMethod(f).getEnvironmentId()).isEqualTo(f.source.getId());
        assertThat(annotatedMethod(f).getEnvironmentId()).isEqualTo(f.source.getId());
    }

    @Test
    void executeMoveRepointsHandRulesAndLeavesProbeRulesBehind() {
        Fixture f = fixture("MIGMOVE");
        Map<String, Object> done = migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("mig-target", "迁移目标", false));
        assertThat(done.get("targetCreated")).isEqualTo(true);
        assertThat(done.get("migratedTotal")).isEqualTo(2);
        assertThat(asMap(done.get("excluded")).get("annotationMethodRules")).isEqualTo(1L);
        Environment target = projectService.listEnvironments(f.project.getId()).stream()
                .filter(env -> env.getCode().equals("mig-target")).findFirst().orElseThrow();
        assertThat(migratableHttp(f).getEnvironmentId()).isEqualTo(target.getId());
        assertThat(manualMethod(f).getEnvironmentId()).isEqualTo(target.getId());
        // The probe-reported rule keeps its environment: its agent binding still names the source.
        assertThat(annotatedMethod(f).getEnvironmentId()).isEqualTo(f.source.getId());

        List<ActivityEvent> events = activityEventRepository
                .findByProjectIdAndActionOrderByIdAsc(f.project.getId(), ActivityService.ACTION_ENV_MIGRATED);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).getSummary()).contains("mig-target");

        // Re-running the move is a harmless no-op (idempotent by definition: nothing is left).
        Map<String, Object> again = migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("mig-target", null, false));
        assertThat(again.get("migratedTotal")).isEqualTo(0);
        assertThat(activityEventRepository
                .findByProjectIdAndActionOrderByIdAsc(f.project.getId(),
                        ActivityService.ACTION_ENV_MIGRATED)).hasSize(1);
    }

    @Test
    void conflictsAreReportedAndProductionOrSelfTargetsAreRefused() {
        Fixture f = fixture("MIGNEST");
        Environment other = projectService.createEnvironment(f.project.getId(),
                new EnvironmentRequest("mig-existing", "已存在", "", false));
        httpRuleService.create(f.project.getId(), httpRequest("occupant", "/same/path", other.getId()));

        Map<String, Object> preview = migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("mig-existing", null, true));
        assertThat(preview.get("targetExists")).isEqualTo(true);
        assertThat(preview.get("targetCreated")).isEqualTo(false);
        assertThat(conflicts(preview)).singleElement()
                .matches(row -> "HTTP".equals(row.get("type")));

        assertThatThrownBy(() -> migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("prod", null, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境");
        assertThatThrownBy(() -> migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("default", null, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("源环境");
        assertThatThrownBy(() -> migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("", null, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("targetCode");
        // Production refusal must hold even when the prod environment already exists.
        projectService.createEnvironment(f.project.getId(),
                new EnvironmentRequest("prod", "生产", "", true));
        assertThatThrownBy(() -> migrateService.migrate(f.source,
                new EnvironmentMigrateRequest("prod", null, false)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("生产环境");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> conflicts(Map<String, Object> payload) {
        return (List<Map<String, Object>>) payload.get("conflicts");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private record Fixture(Project project, Environment source) {
    }

    // All three tests share one in-memory schema, so every lookup is scoped to the fixture project.
    private HttpMockRule migratableHttp(Fixture f) {
        return httpRuleRepository.findAll().stream()
                .filter(rule -> rule.getProjectId().equals(f.project().getId())
                        && rule.getName().equals("migratable"))
                .findFirst().orElseThrow();
    }

    private MethodMockRule manualMethod(Fixture f) {
        return methodRuleRepository.findAll().stream()
                .filter(rule -> rule.getProjectId().equals(f.project().getId())
                        && rule.getClassName().equals("com.example.Manual"))
                .findFirst().orElseThrow();
    }

    private MethodMockRule annotatedMethod(Fixture f) {
        return methodRuleRepository.findAll().stream()
                .filter(rule -> rule.getProjectId().equals(f.project().getId())
                        && rule.getClassName().equals("com.example.Probe"))
                .findFirst().orElseThrow();
    }

    private Fixture fixture(String code) {
        Project project = projectService.create(new ProjectRequest(code, "迁移测试", null));
        Environment source = projectService.ensureDefaultEnvironment(project.getId());
        httpRuleService.create(project.getId(), httpRequest("migratable", "/same/path", source.getId()));
        methodRuleService.create(project.getId(), methodRequest("com.example.Manual", "run",
                source.getId()));
        MethodMockRule probe = methodRuleService.create(project.getId(),
                methodRequest("com.example.Probe", "reported", source.getId()));
        // Simulate a probe-reported rule: the agent flow stamps source=ANNOTATION server-side.
        probe.setSource(AnnotationRuleService.SOURCE_ANNOTATION);
        methodRuleRepository.save(probe);
        return new Fixture(project, source);
    }

    private MethodRuleRequest methodRequest(String className, String methodName, Long environmentId) {
        // className, methodName, argMatchType, argMatchValue, returnJson, priority, enabled,
        // environmentId, confirmAnnotation, expiresAt, permanent, targetIps, targetAgentIds
        return new MethodRuleRequest(className, methodName, "NONE", null, "\"ok\"", 0, true,
                environmentId, null, null, true, null, null);
    }

    private HttpRuleRequest httpRequest(String name, String path, Long environmentId) {
        // Canonical 22-arg constructor: name, path, method, matchHeaders, matchQuery,
        // bodyMatchType, bodyMatchValue, statusCode, contentType, responseBody, responseHeaders,
        // delayMs, priority, enabled, environmentId, expiresAt, permanent, sourceIps, targetHost,
        // matchBody, responseSequence, matchConditions
        return new HttpRuleRequest(name, path, "GET", null, null, null, null, 200,
                "application/json", "{\"migrated\":true}", null, 0, 0, true, environmentId,
                null, true, null, null, null, null, null);
    }
}
