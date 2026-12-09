package com.example.mockplatform.service;

import com.example.mockplatform.entity.LogRetentionRun;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily invocation-log retention, aligned with the check platform's 03:30 schedule. Set
 * {@code mock.logs.cleanup.enabled=false} (or {@code MOCK_LOG_CLEANUP_ENABLED=false}) to disable
 * the automatic pass; the admin-only manual endpoint stays available for an explicit run.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "mock.logs.cleanup.enabled", havingValue = "true", matchIfMissing = true)
public class LogRetentionScheduler {

    private final LogRetentionService retentionService;

    public LogRetentionScheduler(LogRetentionService retentionService) {
        this.retentionService = retentionService;
    }

    @Scheduled(cron = "${mock.logs.cleanup.cron:0 30 3 * * *}")
    public void cleanupExpiredLogs() {
        try {
            LogRetentionRun run = retentionService.cleanup(LogRetentionRun.TRIGGER_SCHEDULED);
            log.info("Scheduled invocation-log retention: status={} deleted={} batches={} cutoff={}",
                    run.getStatus(), run.getDeletedCount(), run.getBatches(), run.getCutoff());
        } catch (RuntimeException e) {
            log.warn("Scheduled invocation-log retention failed: {}", e.getMessage());
        }
    }
}
