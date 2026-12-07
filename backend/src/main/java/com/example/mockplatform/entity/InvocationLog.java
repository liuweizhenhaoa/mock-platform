package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "invocation_logs", indexes = {
        @Index(name = "idx_log_project", columnList = "project_id"),
        @Index(name = "idx_log_type", columnList = "log_type")
})
@Getter
@Setter
@NoArgsConstructor
public class InvocationLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /**
     * HTTP / METHOD / MQ / CACHE
     */
    @Column(name = "log_type", nullable = false, length = 16)
    private String type;

    @Column(length = 512)
    private String target;

    @Column(nullable = false)
    private boolean matched;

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
