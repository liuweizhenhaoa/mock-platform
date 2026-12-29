package com.example.mockplatform.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * Durable「批量回滚台账」row: one applied batch (批量加条件 / 批量改响应) with the pre-batch
 * snapshots of every touched rule, so a rollback survives a service restart instead of living
 * only in the process heap.
 *
 * <p>{@code payload} is the JSON map {@code ruleId -> HttpRuleRequest} captured before the batch;
 * undo restores only the fields inside {@code scope} and consumes the row. The ledger keeps the
 * newest {@code UNDO_LIMIT} rows overall (trim happens on write, mirroring the old deque).</p>
 */
@Entity
@Table(name = "mock_batch_undo_ledger",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_batch_undo_ledger_batch_id",
                columnNames = "batch_id"),
        indexes = @Index(name = "idx_batch_undo_ledger_project", columnList = "project_id"))
@Getter
@Setter
@NoArgsConstructor
public class BatchUndoLedger {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** UUID handed to the console as {@code undoBatchId}; unique so replays can never collide. */
    @Column(name = "batch_id", nullable = false, length = 64)
    private String batchId;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** CONDITIONS / RESPONSE — the field set the rollback may touch. */
    @Column(nullable = false, length = 16)
    private String scope;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** JSON {@code {ruleId: HttpRuleRequest}} of the pre-batch snapshots. */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String payload;
}
