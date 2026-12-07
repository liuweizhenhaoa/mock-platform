package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "invocation_logs", indexes = {
        @Index(name = "idx_log_project", columnList = "project_id"),
        @Index(name = "idx_log_type", columnList = "log_type"),
        @Index(name = "idx_log_matched", columnList = "matched")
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

    /** Stable machine readable reason such as NO_RULE / ARGS_MISMATCH / CONVERSION_FAILED. */
    @Column(length = 64)
    private String missReason;

    @Lob
    @Column(name = "request_headers")
    private String requestHeaders;

    @Lob
    @Column(name = "request_body")
    private String requestBody;

    @Lob
    @Column(name = "request_summary")
    private String requestSummary;

    @Lob
    @Column(name = "response_summary")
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
