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
 * Durable, opt-in idempotency claim for HTTP mock requests that carry an
 * {@code Idempotency-Key} header.
 *
 * <p>Scope is {@code (project_id, environment, idem_key)}. The row is inserted
 * and committed before any rule is evaluated; the unique constraint is the
 * cross-process claim. Field names mirror check's {@code run_idempotency}
 * claim where the concepts overlap: fingerprint, expires_at,
 * lease_expires_at, heartbeat_at and attempt.</p>
 *
 * <p>Completion is marked by {@code completed_at}/{@code response_status}.
 * That is the mock analogue of check's non-null {@code run_id}: once a stored
 * response exists, duplicate requests replay it instead of running rules
 * again. A pending row whose lease expired can be taken over in place and its
 * attempt is incremented.</p>
 */
@Entity
@Table(name = "request_idempotency",
        uniqueConstraints = @UniqueConstraint(
                name = "uq_request_idempotency_scope",
                columnNames = {"project_id", "environment", "idem_key"}),
        indexes = {
                @Index(name = "idx_request_idempotency_expires", columnList = "expires_at"),
                @Index(name = "idx_request_idempotency_lease", columnList = "lease_expires_at"),
                @Index(name = "idx_request_idempotency_instance", columnList = "instance_id")
        })
@Getter
@Setter
@NoArgsConstructor
public class RequestIdempotency {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(nullable = false, length = 64)
    private String environment = "";

    @Column(name = "idem_key", nullable = false, length = 200)
    private String idemKey;

    /** SHA-256 of the request fields that can change the response. */
    @Column(nullable = false, length = 64)
    private String fingerprint;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** How long a completed response stays replayable. */
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /** Lease for the worker that currently owns the pending claim. */
    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;

    @Column(name = "heartbeat_at")
    private Instant heartbeatAt;

    /** Takeover generation: starts at 1 and increments on in-place takeover. */
    @Column(nullable = false)
    private int attempt = 1;

    /**
     * Last mock process that owned or completed this claim. Observability only:
     * it never participates in the scope, uniqueness, lease or takeover rules.
     */
    @Column(name = "instance_id", length = 128)
    private String instanceId;

    @Column(name = "response_status")
    private Integer responseStatus;

    /** Serialized JSON map of header name to values, captured before replay markers. */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseHeaders;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseBody;

    @Column(name = "completed_at")
    private Instant completedAt;

    public boolean isCompleted() {
        return completedAt != null && responseStatus != null;
    }
}
