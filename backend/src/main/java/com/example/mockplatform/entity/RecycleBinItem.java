package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Deleted rule retained for 30 days. The snapshot is the same credential-free JSON used by
 * version history; restoring recreates a fresh rule with a new id.
 */
@Entity
@Table(name = "recycle_bin_items", indexes = {
        @Index(name = "idx_recycle_project", columnList = "project_id, deleted_at")
}, uniqueConstraints = @UniqueConstraint(name = "uk_recycle_resource",
        columnNames = {"resource_type", "resource_id"}))
@Getter
@Setter
@NoArgsConstructor
public class RecycleBinItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id")
    private Long environmentId;

    @Column(name = "environment_code", length = 64)
    private String environmentCode;

    @Column(name = "resource_type", nullable = false, length = 32)
    private String resourceType;

    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

    /** MQ topic id for MQ rules; null for environment-scoped HTTP/method rules. */
    @Column(name = "container_id")
    private Long containerId;

    @Column(name = "resource_name", nullable = false, length = 256)
    private String resourceName;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String snapshot;

    /** Restored with the snapshot so annotation rules do not silently downgrade to MANUAL. */
    @Column(name = "rule_source", length = 16)
    private String ruleSource;

    @Column(name = "annotation_key", length = 512)
    private String annotationKey;

    @Column(name = "agent_id", length = 128)
    private String agentId;

    @Column(name = "annotation_confirmed")
    private Boolean annotationConfirmed;

    @Column(name = "deleted_by", nullable = false, length = 128)
    private String deletedBy;

    @Column(name = "deleted_at", nullable = false, updatable = false)
    private Instant deletedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(nullable = false)
    private boolean restored = false;

    @Column(name = "restored_at")
    private Instant restoredAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (deletedAt == null) {
            deletedAt = now;
        }
        if (expiresAt == null) {
            expiresAt = deletedAt.plusSeconds(30L * 24 * 3600);
        }
    }
}
