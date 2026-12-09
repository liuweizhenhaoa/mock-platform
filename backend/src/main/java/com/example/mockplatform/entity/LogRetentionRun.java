package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * One invocation-log retention pass. This is the durable audit trail for scheduled and manual
 * cleanup, separate from project activity: activity events describe configuration changes and are
 * intentionally never removed by retention.
 */
@Entity
@Table(name = "log_retention_runs", indexes = {
        @Index(name = "idx_log_retention_started", columnList = "started_at")
})
@Getter
@Setter
@NoArgsConstructor
public class LogRetentionRun {

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";

    public static final String TRIGGER_SCHEDULED = "SCHEDULED";
    public static final String TRIGGER_MANUAL = "MANUAL";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "trigger_type", nullable = false, length = 16)
    private String triggerType;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "retention_days", nullable = false)
    private int retentionDays;

    @Column(name = "batch_size", nullable = false)
    private int batchSize;

    /** Logs with created_at strictly before this instant were eligible for deletion. */
    @Column(nullable = false)
    private Instant cutoff;

    @Column(name = "deleted_count", nullable = false)
    private long deletedCount;

    /** Configured HTTP idempotency TTL when this pass also pruned expired claims. */
    @Column(name = "idempotency_ttl_hours")
    private Integer idempotencyTtlHours;

    /** Claims with expires_at at or before this instant were eligible for deletion. */
    @Column(name = "idempotency_cutoff")
    private Instant idempotencyCutoff;

    /** Optional for rows written before claim cleanup was part of this pass. */
    @Column(name = "deleted_idempotency_count")
    private Long deletedIdempotencyCount;

    @Column(name = "idempotency_batches")
    private Integer idempotencyBatches;

    @Column(nullable = false)
    private int batches;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "finished_at", nullable = false)
    private Instant finishedAt;

    @Column(name = "error_message", length = 1000)
    private String errorMessage;
}
