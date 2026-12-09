package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.LogRetentionRun;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RequestIdempotency;
import com.example.mockplatform.repository.ActivityEventRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.LogRetentionRunRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.repository.RequestIdempotencyRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Invocation-log retention: 90-day boundary, independent batches, idempotence, audit and the
 * guarantee that rules / projects / activity events are not part of the deletion scope.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:logretention;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class LogRetentionIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-09T00:00:00Z");

    @Autowired
    private LogRetentionService retentionService;
    @Autowired
    private InvocationLogRepository logRepository;
    @Autowired
    private LogRetentionRunRepository runRepository;
    @Autowired
    private ProjectRepository projectRepository;
    @Autowired
    private HttpMockRuleRepository httpRuleRepository;
    @Autowired
    private ActivityEventRepository activityRepository;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private RequestIdempotencyRepository idempotencyRepository;

    @BeforeEach
    void clearRetentionState() {
        // The H2 context is shared by this class; cleanup counts and audits must not leak between
        // test methods.
        logRepository.deleteAll();
        runRepository.deleteAll();
        idempotencyRepository.deleteAll();
    }

    @Test
    void defaultsToNinetyDaysAndDeletesOnlyLogsStrictlyOlderThanTheCutoff() {
        assertThat(retentionService.retentionDays()).isEqualTo(90);
        assertThat(retentionService.batchSize()).isEqualTo(1000);
        assertThat(retentionService.scheduledEnabled()).isTrue();

        InvocationLog inside89 = log(null, null, NOW.minus(89, ChronoUnit.DAYS));
        InvocationLog exactly90 = log(null, null, NOW.minus(90, ChronoUnit.DAYS));
        InvocationLog olderThan90 = log(null, null,
                NOW.minus(90, ChronoUnit.DAYS).minusSeconds(1));
        InvocationLog outside91 = log(null, null, NOW.minus(91, ChronoUnit.DAYS));
        InvocationLog recent = log(null, null, NOW);

        LogRetentionRun run = retentionService.cleanup(NOW, 90, 2,
                LogRetentionRun.TRIGGER_MANUAL);

        assertThat(logRepository.existsById(inside89.getId())).isTrue();
        // The cutoff is exclusive, matching the check platform: exactly 90 days old is kept
        // until the next pass makes it strictly older.
        assertThat(logRepository.existsById(exactly90.getId())).isTrue();
        assertThat(logRepository.existsById(olderThan90.getId())).isFalse();
        assertThat(logRepository.existsById(outside91.getId())).isFalse();
        assertThat(logRepository.existsById(recent.getId())).isTrue();

        assertThat(run.getStatus()).isEqualTo(LogRetentionRun.STATUS_SUCCESS);
        assertThat(run.getTriggerType()).isEqualTo(LogRetentionRun.TRIGGER_MANUAL);
        assertThat(run.getRetentionDays()).isEqualTo(90);
        assertThat(run.getBatchSize()).isEqualTo(2);
        assertThat(run.getCutoff()).isEqualTo(NOW.minus(90, ChronoUnit.DAYS));
        assertThat(run.getDeletedCount()).isEqualTo(2);
        assertThat(run.getBatches()).isEqualTo(1);
        assertThat(run.getStartedAt()).isNotNull();
        assertThat(run.getFinishedAt()).isNotNull();
    }

    @Test
    void repeatedCleanupIsIdempotentAndNeverDeletesRulesProjectsOrActivity() {
        Project project = project("RETKEEP");
        HttpMockRule rule = httpRuleService.create(project.getId(),
                httpRequest("retention-keep", "/retention-keep"));
        long activityBefore = activityRepository.count();

        InvocationLog oldLinked = log(project.getId(), rule.getId(),
                NOW.minus(120, ChronoUnit.DAYS));
        InvocationLog recentLinked = log(project.getId(), rule.getId(), NOW.minus(1, ChronoUnit.DAYS));

        LogRetentionRun first = retentionService.cleanup(NOW, 90, 100,
                LogRetentionRun.TRIGGER_SCHEDULED);
        LogRetentionRun second = retentionService.cleanup(NOW, 90, 100,
                LogRetentionRun.TRIGGER_SCHEDULED);

        assertThat(first.getDeletedCount()).isEqualTo(1);
        assertThat(second.getDeletedCount()).isZero();
        assertThat(second.getBatches()).isZero();
        assertThat(logRepository.existsById(oldLinked.getId())).isFalse();
        assertThat(logRepository.existsById(recentLinked.getId())).isTrue();

        assertThat(projectRepository.existsById(project.getId())).isTrue();
        assertThat(httpRuleRepository.existsById(rule.getId())).isTrue();
        assertThat(activityRepository.count()).isEqualTo(activityBefore);
        assertThat(runRepository.findAll())
                .extracting(LogRetentionRun::getStatus)
                .containsExactlyInAnyOrder(LogRetentionRun.STATUS_SUCCESS,
                        LogRetentionRun.STATUS_SUCCESS);
    }

    @Test
    void largeBacklogIsDeletedInIndependentBatches() {
        for (int i = 0; i < 5; i++) {
            log(null, null, NOW.minus(100 + i, ChronoUnit.DAYS));
        }

        LogRetentionRun run = retentionService.cleanup(NOW, 90, 2,
                LogRetentionRun.TRIGGER_MANUAL);

        assertThat(run.getDeletedCount()).isEqualTo(5);
        assertThat(run.getBatches()).isEqualTo(3);
        assertThat(logRepository.count()).isZero();
    }

    @Test
    void manualAdminEndpointRunsCleanupAndExposesAudit() throws Exception {
        log(null, null, NOW.minus(200, ChronoUnit.DAYS));

        mockMvc.perform(post("/api/maintenance/logs/cleanup")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(LogRetentionRun.STATUS_SUCCESS))
                .andExpect(jsonPath("$.triggerType").value(LogRetentionRun.TRIGGER_MANUAL))
                .andExpect(jsonPath("$.deletedCount").value(1));

        mockMvc.perform(get("/api/maintenance/logs/retention")
                        .header("Host", "127.0.0.1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.retentionDays").value(90))
                .andExpect(jsonPath("$.batchSize").value(1000))
                .andExpect(jsonPath("$.scheduledEnabled").value(true))
                .andExpect(jsonPath("$.runs[0].status").value(LogRetentionRun.STATUS_SUCCESS));

        assertThat(runRepository.count()).isGreaterThanOrEqualTo(1);
    }

    private Project project(String codePrefix) {
        String code = codePrefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, codePrefix + " test", null));
    }

    private HttpRuleRequest httpRequest(String name, String path) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{}", null, 0, 0, true, null, null, true, null, null);
    }

    private InvocationLog log(Long projectId, Long ruleId, Instant createdAt) {
        InvocationLog entry = new InvocationLog();
        entry.setProjectId(projectId);
        entry.setType("HTTP");
        entry.setTarget("GET /retention-probe");
        entry.setMatched(ruleId != null);
        entry.setRuleId(ruleId);
        entry.setDurationMs(1);
        entry.setCreatedAt(createdAt);
        InvocationLog saved = logRepository.save(entry);
        logRepository.flush();
        return saved;
    }

    @Test
    void prunesOnlyExpiredIdempotencyClaimsAndAuditsThePass() {
        RequestIdempotency live = claim("live", NOW.plus(1, ChronoUnit.HOURS), false);
        RequestIdempotency expiredPending = claim("pending", NOW.minus(1, ChronoUnit.SECONDS), false);
        RequestIdempotency expiredCompleted = claim("done", NOW.minus(1, ChronoUnit.HOURS), true);
        RequestIdempotency exactlyExpired = claim("boundary", NOW, true);

        LogRetentionRun run = retentionService.cleanup(NOW, 90, 1, 24,
                LogRetentionRun.TRIGGER_MANUAL);

        assertThat(idempotencyRepository.existsById(live.getId())).isTrue();
        assertThat(idempotencyRepository.existsById(expiredPending.getId())).isFalse();
        assertThat(idempotencyRepository.existsById(expiredCompleted.getId())).isFalse();
        // expires_at <= now is expired, matching the replay check in acquire().
        assertThat(idempotencyRepository.existsById(exactlyExpired.getId())).isFalse();
        assertThat(run.getDeletedIdempotencyCount()).isEqualTo(3L);
        assertThat(run.getIdempotencyBatches()).isEqualTo(3);
        assertThat(run.getIdempotencyTtlHours()).isEqualTo(24);
        assertThat(run.getIdempotencyCutoff()).isEqualTo(NOW);

        LogRetentionRun second = retentionService.cleanup(NOW, 90, 1, 24,
                LogRetentionRun.TRIGGER_MANUAL);
        assertThat(second.getDeletedIdempotencyCount()).isZero();
        assertThat(second.getIdempotencyBatches()).isZero();
    }

    private RequestIdempotency claim(String key, Instant expiresAt, boolean completed) {
        RequestIdempotency claim = new RequestIdempotency();
        claim.setProjectId(1L);
        claim.setEnvironment("default");
        claim.setIdemKey("retention-" + key);
        claim.setFingerprint("f".repeat(64));
        claim.setCreatedAt(NOW.minus(2, ChronoUnit.DAYS));
        claim.setExpiresAt(expiresAt);
        claim.setLeaseExpiresAt(completed ? null : NOW.minus(1, ChronoUnit.MINUTES));
        claim.setHeartbeatAt(NOW.minus(1, ChronoUnit.MINUTES));
        if (completed) {
            claim.setResponseStatus(200);
            claim.setResponseHeaders("{}");
            claim.setResponseBody("{\"ok\":true}");
            claim.setCompletedAt(NOW.minus(1, ChronoUnit.HOURS));
        }
        return idempotencyRepository.saveAndFlush(claim);
    }
}
