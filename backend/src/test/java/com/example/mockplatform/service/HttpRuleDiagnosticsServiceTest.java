package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.InvocationLogRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HttpRuleDiagnosticsServiceTest {

    private final HttpRuleService ruleService = mock(HttpRuleService.class);
    private final InvocationLogRepository logRepository = mock(InvocationLogRepository.class);
    private final HttpRuleDiagnosticsService service = new HttpRuleDiagnosticsService(
            ruleService, logRepository);

    @Test
    void reportsExpiryDuplicatesAndStaleRulesWithoutChangingAnything() {
        Instant now = Instant.now();
        HttpMockRule expired = rule(1L, "GET", "/old", true, now.minus(1, ChronoUnit.HOURS),
                now.minus(10, ChronoUnit.DAYS));
        HttpMockRule expiring = rule(2L, "GET", "/soon", true, now.plus(2, ChronoUnit.HOURS),
                now.minus(10, ChronoUnit.DAYS));
        HttpMockRule duplicateA = rule(3L, "POST", "/orders", true, null,
                now.minus(60, ChronoUnit.DAYS));
        HttpMockRule duplicateB = rule(4L, "POST", "/orders", true, null,
                now.minus(1, ChronoUnit.DAYS));
        HttpMockRule disabled = rule(5L, "DELETE", "/gone", false, null,
                now.minus(1, ChronoUnit.DAYS));
        when(ruleService.list(1L, "dev")).thenReturn(
                List.of(expired, expiring, duplicateA, duplicateB, disabled));
        when(logRepository.lastHitByRule(1L, "HTTP", "dev")).thenReturn(List.<Object[]>of(
                new Object[]{3L, now.minus(40, ChronoUnit.DAYS)}));

        Map<String, Object> report = service.diagnose(1L, "dev");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> issues = (List<Map<String, Object>>) report.get("issues");

        assertThat(summary).containsEntry("rules", 5)
                .containsEntry("expired", 1)
                .containsEntry("expiringSoon", 1)
                .containsEntry("disabled", 1)
                .containsEntry("duplicateGroups", 1)
                .containsEntry("unused", 1);
        assertThat(issues).extracting(issue -> issue.get("kind"))
                .contains("EXPIRED", "EXPIRING_SOON", "DUPLICATE", "UNUSED", "DISABLED");
        Map<String, Object> duplicateIssue = issues.stream()
                .filter(issue -> "DUPLICATE".equals(issue.get("kind")))
                .findFirst().orElseThrow();
        assertThat((List<?>) duplicateIssue.get("relatedRuleIds")).hasSize(1);
        assertThat(issues.get(0).get("severity")).isEqualTo("error");
    }

    private HttpMockRule rule(Long id, String method, String path, boolean enabled,
                              Instant expiresAt, Instant createdAt) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setName(method + " " + path);
        rule.setMethod(method);
        rule.setPath(path);
        rule.setEnabled(enabled);
        rule.setExpiresAt(expiresAt);
        rule.setCreatedAt(createdAt);
        rule.setStatusCode(200);
        rule.setContentType("application/json");
        rule.setResponseBody("{}");
        return rule;
    }
}
