package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "invocation_logs", indexes = {
        @Index(name = "idx_log_project", columnList = "project_id"),
        @Index(name = "idx_log_type", columnList = "log_type"),
        @Index(name = "idx_log_matched", columnList = "matched"),
        @Index(name = "idx_log_trace", columnList = "trace_id"),
        @Index(name = "idx_log_client_trace", columnList = "client_trace_id"),
        @Index(name = "idx_log_trade_batch", columnList = "trade_batch"),
        @Index(name = "idx_log_instance", columnList = "instance_id"),
        @Index(name = "idx_log_created_at", columnList = "created_at")
})
@Getter
@Setter
@NoArgsConstructor
public class InvocationLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * Null only for HTTP requests that reference an unknown project code, where no project log
     * page exists. Such rows keep the diagnosis locally (missReason=PROJECT_NOT_FOUND).
     */
    @Column(name = "project_id")
    private Long projectId;

    /**
     * HTTP / METHOD / MQ / CACHE
     */
    @Column(name = "log_type", nullable = false, length = 16)
    private String type;

    /** Correlation id returned to callers as X-Mock-Trace-Id. Null on legacy rows. */
    @Column(name = "trace_id", length = 40)
    private String traceId;

    /**
     * Caller-provided X-Trace-Id. Stored only as an extra lookup key; routing and
     * X-Mock-Trace-Id always use the platform generated {@link #traceId}.
     */
    @Column(name = "client_trace_id", length = 128)
    private String clientTraceId;

    /** Caller-provided X-Trade-Batch, used to group a TradeAgent batch in the log page. */
    @Column(name = "trade_batch", length = 128)
    private String tradeBatch;

    /**
     * Instance/node that served the call. Null on rows written before attribution existed or when
     * the platform could not derive an id. Additive and nullable: old databases keep working.
     */
    @Column(name = "instance_id", length = 128)
    private String instanceId;

    /**
     * Environment code for HTTP/METHOD calls. Null for project-level MQ/CACHE logs and for
     * legacy rows created before environments were enforced.
     */
    @Column(length = 64)
    private String environment;

    @Column(length = 512)
    private String target;

    @Column(nullable = false)
    private boolean matched;

    /** Matched rule id, null when nothing matched (or the mock type has no rules). */
    private Long ruleId;

    @Column(length = 255)
    private String ruleName;

    /**
     * Version of the matched rule at call time. Snapshot rows keep both the immutable version id
     * and its 1-based number so a trace can be joined back to the exact rule configuration.
     */
    @Column(name = "rule_version_id")
    private Long ruleVersionId;

    @Column(name = "rule_version")
    private Integer ruleVersion;

    /**
     * Filled at read time from the rule's creator so the log detail can show who owns the rule.
     * Not persisted: a deleted rule simply loses this enrichment.
     */
    @jakarta.persistence.Transient
    private String ruleOwner;

    /** Stable machine readable reason such as NO_RULE / ARGS_MISMATCH / CONVERSION_FAILED. */
    @Column(length = 64)
    private String missReason;

    /** TCP peer address seen by the platform (X-Forwarded-For is not trusted). */
    @Column(name = "remote_ip", length = 64)
    private String remoteIp;

    /** Concrete HTTP request fields, stored for replay/curl from the log detail. */
    @Column(name = "http_method", length = 16)
    private String httpMethod;

    @Column(name = "request_path", length = 512)
    private String requestPath;

    @Column(name = "request_query", length = 2048)
    private String requestQuery;

    /**
     * JSON diagnostics: every candidate rule and the exact condition(s) it failed. Kept as a
     * separate detail payload so list pages can render without parsing it.
     */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = Integer.MAX_VALUE, columnDefinition = "text")
    private String diagnostics;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "request_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String requestHeaders;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "request_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String requestBody;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "request_summary", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String requestSummary;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_summary", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseSummary;

    @Column(name = "duration_ms", nullable = false)
    private long durationMs;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
