package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Conflict confirmation must compare every matching condition and priority, not only
 * method+path: a scenario rule and the base rule legitimately share POST /pay.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:rule-conflict;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class HttpRuleConflictIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService ruleService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @Test
    void samePathWithDifferentHeadersOrPriorityIsNotAConflict() {
        Project project = project("CONFLICT-A");
        ruleService.create(project.getId(), request("base", Map.of(), "NONE", null, 0));
        HttpMockRule scenario = ruleService.create(project.getId(), request("scenario header",
                Map.of("X-Mock-Scenario", "pay-timeout"), "NONE", null, 100));
        markOtherOwner(scenario);

        // Same method+path+target, but the header conditions differ: this is exactly the base +
        // scenario pattern the review requires to keep working without a dialog.
        assertThatCode(() -> ruleService.create(project.getId(), request("different header",
                Map.of("X-Mock-Scenario", "pay-5xx"), "NONE", null, 100)))
                .doesNotThrowAnyException();

        // Same header conditions but a different priority: precedence, not duplication.
        assertThatCode(() -> ruleService.create(project.getId(), request("same header lower priority",
                Map.of("X-Mock-Scenario", "pay-timeout"), "NONE", null, 50)))
                .doesNotThrowAnyException();
    }

    @Test
    void identicalConditionsAndPriorityReportConflictWithConditionsAndNoDifferences() {
        Project project = project("CONFLICT-B");
        HttpMockRule existing = ruleService.create(project.getId(),
                request("existing", Map.of("X-Mock-Scenario", "pay-5xx"), "JSON",
                        "{\"orderNo\":\"*\"}", 100));
        markOtherOwner(existing);

        assertThatThrownBy(() -> ruleService.create(project.getId(),
                request("duplicate", Map.of("X-Mock-Scenario", "pay-5xx"), "JSON",
                        "{\"orderNo\":\"*\"}", 100)))
                .isInstanceOfSatisfying(ConflictException.class, conflict -> {
                    assertThat(conflict.getMessage()).contains("条件完全相同");
                    assertThat(conflict.getConflicts()).hasSize(1);
                    Map<String, Object> entry = conflict.getConflicts().get(0);
                    assertThat(entry.get("ruleId")).isEqualTo(existing.getId());
                    assertThat(entry.get("priority")).isEqualTo(100);
                    @SuppressWarnings("unchecked")
                    Map<String, Object> conditions = (Map<String, Object>) entry.get("conditions");
                    assertThat(conditions.get("matchHeaders"))
                            .isEqualTo(Map.of("x-mock-scenario", "pay-5xx"));
                    assertThat(conditions.get("bodyMatchType")).isEqualTo("JSON");
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> differences =
                            (List<Map<String, Object>>) entry.get("differences");
                    assertThat(differences).isEmpty();
                });
    }

    @Test
    void headerKeysAndJsonBodyFieldOrderAreComparedSemantically() {
        Project project = project("CONFLICT-C");
        HttpMockRule existing = ruleService.create(project.getId(),
                request("existing", Map.of("X-Mock-Scenario", "pay-timeout"), "JSON",
                        "{\"orderNo\":\"*\",\"amount\":10}", 100));
        markOtherOwner(existing);

        assertThatThrownBy(() -> ruleService.create(project.getId(),
                request("same but reordered", Map.of("x-mock-scenario", "Pay-Timeout"), "JSON",
                        "{\"amount\":10,\"orderNo\":\"*\"}", 100)))
                .isInstanceOf(ConflictException.class);
    }

    private void markOtherOwner(HttpMockRule rule) {
        HttpMockRule reloaded = ruleRepository.findById(rule.getId()).orElseThrow();
        reloaded.setCreatedBy("someone-else");
        ruleRepository.save(reloaded);
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }

    private HttpRuleRequest request(String name, Map<String, String> headers,
                                    String bodyMatchType, String bodyMatchValue, int priority) {
        return new HttpRuleRequest(name, "/pay", "POST", headers, null,
                bodyMatchType, bodyMatchValue, 200, "application/json", "{\"success\":true}",
                null, 0, priority, true, null, null, true, null, null);
    }
}
