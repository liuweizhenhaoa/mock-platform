package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Last known state of one Java agent JVM attached to a project.
 *
 * <p>Rows are keyed by (projectId, agentId) where agentId is the agent's stable logical id, so a
 * restart updates the same row. instanceId (host|pid|startTime) is refreshed on every process
 * start and lets the platform ignore a late offline report from a previous JVM.</p>
 */
@Entity
@Table(name = "agent_statuses",
        uniqueConstraints = @UniqueConstraint(name = "uk_agent_status_project_agent",
                columnNames = {"project_id", "agent_id"}),
        indexes = @Index(name = "idx_agent_status_project", columnList = "project_id"))
@Getter
@Setter
@NoArgsConstructor
public class AgentStatus {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "agent_id", nullable = false, length = 64)
    private String agentId;

    /** host|pid|startTime of the current JVM; changes on every restart while agentId stays stable. */
    @Column(name = "instance_id", length = 128)
    private String instanceId;

    /** Environment code reported by the agent; blank selects the project default. */
    @Column(length = 64)
    private String environment;

    /** TCP peer address observed by the platform. Never taken from X-Forwarded-For. */
    @Column(name = "remote_ip", length = 64)
    private String remoteIp;

    @Column(nullable = false)
    private Instant lastHeartbeatAt;

    /** Set by POST /api/agent/offline (graceful shutdown). Cleared by the next heartbeat. */
    @Column(name = "offline_at")
    private Instant offlineAt;

    /** SHUTDOWN for an explicit offline report; null while online or after a TTL timeout. */
    @Column(name = "offline_reason", length = 32)
    private String offlineReason;

    @Column(name = "heartbeat_seconds")
    private Integer heartbeatSeconds;

    private Long pid;

    @Column(name = "host_name", length = 255)
    private String host;

    private Instant startedAt;

    private Instant lastRefreshAt;

    private Integer loadedRules;

    private Integer instrumentedClasses;

    @Column(length = 64)
    private String version;

    /**
     * Raw ruleStatuses JSON from the latest heartbeat. Kept as JSON because it is a snapshot
     * display value; per-rule validation state is also projected onto mock_method_rules.
     */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "rule_statuses_json", length = Integer.MAX_VALUE, columnDefinition = "text")
    private String ruleStatusesJson;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
