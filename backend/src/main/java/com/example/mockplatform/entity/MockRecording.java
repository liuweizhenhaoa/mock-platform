package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/** One redacted outbound request/response pair uploaded by an opted-in probe. */
@Entity
@Table(name = "mock_recordings", indexes = {
        @Index(name = "idx_recording_project_env", columnList = "project_id,environment_id"),
        @Index(name = "idx_recording_recorded_at", columnList = "recorded_at"),
        @Index(name = "idx_recording_expires_at", columnList = "expires_at")
})
@Getter
@Setter
@NoArgsConstructor
public class MockRecording {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(name = "agent_id", length = 128)
    private String agentId;

    @Column(nullable = false, length = 16)
    private String method;

    @Column(nullable = false, length = 1024)
    private String path;

    @Column(length = 2048)
    private String query;

    @Column(name = "target_host", length = 255)
    private String targetHost;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "request_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String requestHeaders;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "request_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String requestBody;

    @Column(name = "request_truncated", nullable = false)
    private boolean requestTruncated;

    @Column(name = "request_skipped", nullable = false)
    private boolean requestSkipped;

    @Column(name = "response_status")
    private Integer responseStatus;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_headers", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseHeaders;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "response_body", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String responseBody;

    @Column(name = "response_truncated", nullable = false)
    private boolean responseTruncated;

    @Column(name = "response_skipped", nullable = false)
    private boolean responseSkipped;

    @Column(name = "content_type", length = 255)
    private String contentType;

    @Column(name = "duration_ms", nullable = false)
    private long durationMs;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
}
