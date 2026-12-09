package com.example.mockplatform.service;

import com.example.mockplatform.entity.LogRetentionRun;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.LogRetentionRunRepository;
import com.example.mockplatform.repository.RequestIdempotencyRepository;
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
 * is idempotent and works without {@code DELETE ... LIMIT} dialect support. It also prunes
 * {@code request_idempotency} rows whose TTL has elapsed; live leases and replayable responses
 * always carry a future {@code expires_at} and are never eligible. Rules, projects, runs and
 * project activity events are never deleted here: project deletion remains the only path that
 * cascades activity events.</p>
 */
@Slf4j
@Service
public class LogRetentionService {

    private final InvocationLogRepository logRepository;
    private final LogRetentionRunRepository runRepository;
    private final RequestIdempotencyRepository idempotencyRepository;
    private final int retentionDays;
    private final int batchSize;
    private final int idempotencyTtlHours;
    private final boolean scheduledEnabled;

    public LogRetentionService(InvocationLogRepository logRepository,
                               LogRetentionRunRepository runRepository,
                               RequestIdempotencyRepository idempotencyRepository,
                               @Value("${mock.logs.retention-days:90}") int retentionDays,
                               @Value("${mock.logs.cleanup.batch-size:1000}") int batchSize,
                               @Value("${mock.idempotency.ttl-hours:24}") int idempotencyTtlHours,
                               @Value("${mock.logs.cleanup.enabled:true}") boolean scheduledEnabled) {
        this.logRepository = logRepository;
        this.runRepository = runRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.retentionDays = Math.max(1, retentionDays);
        this.batchSize = Math.max(1, batchSize);
        this.idempotencyTtlHours = Math.max(1, idempotencyTtlHours);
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

    public int idempotencyTtlHours() {
        return idempotencyTtlHours;
    }

    public LogRetentionRun cleanup(String triggerType) {
        return cleanup(Instant.now(), retentionDays, batchSize, idempotencyTtlHours, triggerType);
    }

    /** Keeps the pre-claim-cleanup seam for callers/tests that only exercise log retention. */
    public LogRetentionRun cleanup(Instant now, int retentionDays, int batchSize, String triggerType) {
        return cleanup(now, retentionDays, batchSize, idempotencyTtlHours, triggerType);
    }

    /**
     * Runs one cleanup pass against an explicit clock/window. The overload keeps boundary tests
     * deterministic and is also the seam for a future manual "clean now" request. Expired claims
     * are pruned in the same pass: their {@code expires_at} is an absolute instant, so live
     * leases and replayable responses are never eligible.
     */
    public LogRetentionRun cleanup(Instant now, int retentionDays, int batchSize,
                                   int idempotencyTtlHours, String triggerType) {
        int effectiveDays = Math.max(1, retentionDays);
        int effectiveBatchSize = Math.max(1, batchSize);
        int effectiveTtlHours = Math.max(1, idempotencyTtlHours);
        Instant cutoff = now.minus(effectiveDays, ChronoUnit.DAYS);
        Instant claimCutoff = now;
        Instant startedAt = Instant.now();
        String trigger = triggerType == null || triggerType.isBlank()
                ? LogRetentionRun.TRIGGER_MANUAL : triggerType;

        long deleted = 0;
        int batches = 0;
        long deletedClaims = 0;
        int claimBatches = 0;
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
            while (true) {
                List<Long> ids = idempotencyRepository.findIdsExpiredBefore(
                        claimCutoff, PageRequest.of(0, effectiveBatchSize));
                if (ids.isEmpty()) {
                    break;
                }
                int removed = idempotencyRepository.deleteExpiredByIdIn(ids, claimCutoff);
                claimBatches++;
                if (removed > 0) {
                    deletedClaims += removed;
                }
                if (removed == 0) {
                    break;
                }
            }
            LogRetentionRun run = audit(trigger, LogRetentionRun.STATUS_SUCCESS,
                    effectiveDays, effectiveBatchSize, effectiveTtlHours, cutoff, claimCutoff,
                    deleted, batches, deletedClaims, claimBatches, startedAt, null);
            if (deleted > 0 || deletedClaims > 0) {
                log.info("Retention deleted {} logs ({} batches) and {} expired idempotency claims "
                                + "({} batches); log cutoff={} days={}, claim cutoff={} ttlHours={}",
                        deleted, batches, deletedClaims, claimBatches, cutoff, effectiveDays,
                        claimCutoff, effectiveTtlHours);
            } else {
                log.debug("Retention found nothing to delete (log cutoff={}, days={}, "
                                + "claim cutoff={}, ttlHours={})",
                        cutoff, effectiveDays, claimCutoff, effectiveTtlHours);
            }
            return run;
        } catch (RuntimeException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (message.length() > 1000) {
                message = message.substring(0, 1000);
            }
            audit(trigger, LogRetentionRun.STATUS_FAILED,
                    effectiveDays, effectiveBatchSize, effectiveTtlHours, cutoff, claimCutoff,
                    deleted, batches, deletedClaims, claimBatches, startedAt, message);
            log.warn("Retention failed after {} logs / {} batches and {} claims / {} batches: {}",
                    deleted, batches, deletedClaims, claimBatches, message);
            throw e;
        }
    }

    private LogRetentionRun audit(String trigger, String status, int days, int size, int ttlHours,
                                  Instant cutoff, Instant claimCutoff, long deleted, int batches,
                                  long deletedClaims, int claimBatches, Instant startedAt,
                                  String error) {
        LogRetentionRun run = new LogRetentionRun();
        run.setTriggerType(trigger);
        run.setStatus(status);
        run.setRetentionDays(days);
        run.setBatchSize(size);
        run.setCutoff(cutoff);
        run.setDeletedCount(deleted);
        run.setBatches(batches);
        run.setIdempotencyTtlHours(ttlHours);
        run.setIdempotencyCutoff(claimCutoff);
        run.setDeletedIdempotencyCount(deletedClaims);
        run.setIdempotencyBatches(claimBatches);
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
