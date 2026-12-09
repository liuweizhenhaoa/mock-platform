package com.example.mockplatform.service;

import com.example.mockplatform.entity.LogRetentionRun;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.LogRetentionRunRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Deletes invocation logs outside the configured retention window.
 *
 * <p>Each batch is selected by a JPQL id query and deleted by its own transaction, so the service
 * is idempotent and works without {@code DELETE ... LIMIT} dialect support. Only
 * {@code invocation_logs} is touched: rules, projects, runs and project activity events are never
 * deleted here. Project deletion remains the only path that cascades activity events.</p>
 */
@Slf4j
@Service
public class LogRetentionService {

    private final InvocationLogRepository logRepository;
    private final LogRetentionRunRepository runRepository;
    private final int retentionDays;
    private final int batchSize;
    private final boolean scheduledEnabled;

    public LogRetentionService(InvocationLogRepository logRepository,
                               LogRetentionRunRepository runRepository,
                               @Value("${mock.logs.retention-days:90}") int retentionDays,
                               @Value("${mock.logs.cleanup.batch-size:1000}") int batchSize,
                               @Value("${mock.logs.cleanup.enabled:true}") boolean scheduledEnabled) {
        this.logRepository = logRepository;
        this.runRepository = runRepository;
        this.retentionDays = Math.max(1, retentionDays);
        this.batchSize = Math.max(1, batchSize);
        this.scheduledEnabled = scheduledEnabled;
    }

    public int retentionDays() {
        return retentionDays;
    }

    public int batchSize() {
        return batchSize;
    }

    public boolean scheduledEnabled() {
        return scheduledEnabled;
    }

    public LogRetentionRun cleanup(String triggerType) {
        return cleanup(Instant.now(), retentionDays, batchSize, triggerType);
    }

    /**
     * Runs one cleanup pass against an explicit clock/window. The overload keeps boundary tests
     * deterministic and is also the seam for a future manual "clean now" request.
     */
    public LogRetentionRun cleanup(Instant now, int retentionDays, int batchSize, String triggerType) {
        int effectiveDays = Math.max(1, retentionDays);
        int effectiveBatchSize = Math.max(1, batchSize);
        Instant cutoff = now.minus(effectiveDays, ChronoUnit.DAYS);
        Instant startedAt = Instant.now();
        String trigger = triggerType == null || triggerType.isBlank()
                ? LogRetentionRun.TRIGGER_MANUAL : triggerType;

        long deleted = 0;
        int batches = 0;
        try {
            while (true) {
                List<Long> ids = logRepository.findIdsCreatedBefore(
                        cutoff, PageRequest.of(0, effectiveBatchSize));
                if (ids.isEmpty()) {
                    break;
                }
                int removed = logRepository.deleteAllByIdIn(ids);
                batches++;
                if (removed > 0) {
                    deleted += removed;
                }
                // A concurrent pass may have consumed the batch. Stop on zero progress instead of
                // spinning; the next run can continue with whatever remains.
                if (removed == 0) {
                    break;
                }
            }
            LogRetentionRun run = audit(trigger, LogRetentionRun.STATUS_SUCCESS,
                    effectiveDays, effectiveBatchSize, cutoff, deleted, batches,
                    startedAt, null);
            if (deleted > 0) {
                log.info("Invocation log retention deleted {} rows in {} batches (cutoff={}, days={})",
                        deleted, batches, cutoff, effectiveDays);
            } else {
                log.debug("Invocation log retention found nothing to delete (cutoff={}, days={})",
                        cutoff, effectiveDays);
            }
            return run;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (message.length() > 1000) {
                message = message.substring(0, 1000);
            }
            audit(trigger, LogRetentionRun.STATUS_FAILED,
                    effectiveDays, effectiveBatchSize, cutoff, deleted, batches,
                    startedAt, message);
            log.warn("Invocation log retention failed after {} rows / {} batches: {}",
                    deleted, batches, message);
            throw e;
        }
    }

    private LogRetentionRun audit(String trigger, String status, int days, int size, Instant cutoff,
                                  long deleted, int batches, Instant startedAt, String error) {
        LogRetentionRun run = new LogRetentionRun();
        run.setTriggerType(trigger);
        run.setStatus(status);
        run.setRetentionDays(days);
        run.setBatchSize(size);
        run.setCutoff(cutoff);
        run.setDeletedCount(deleted);
        run.setBatches(batches);
        run.setStartedAt(startedAt);
        run.setFinishedAt(Instant.now());
        run.setErrorMessage(error);
        try {
            return runRepository.save(run);
        } catch (RuntimeException e) {
            // The deletion has already committed per batch. Never turn an audit write failure into
            // a misleading cleanup failure; surface it in the service log instead.
            log.warn("Unable to persist invocation-log retention audit: {}", e.getMessage());
            return run;
        }
    }

    public List<LogRetentionRun> recentRuns() {
        return runRepository.findTop20ByOrderByIdDesc();
    }
}
