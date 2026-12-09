package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Immutable version snapshot for HTTP, method and MQ rules. Snapshots contain configuration only,
 * never agent/mock tokens or passwords.
 */
@Entity
@Table(name = "rule_versions", indexes = {
        @Index(name = "idx_version_resource", columnList = "resource_type, resource_id, version_number"),
        @Index(name = "idx_version_project", columnList = "project_id")
}, uniqueConstraints = @UniqueConstraint(name = "uk_version_resource_number",
        columnNames = {"resource_type", "resource_id", "version_number"}))
@Getter
@Setter
@NoArgsConstructor
public class RuleVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id")
    private Long environmentId;

    @Column(name = "resource_type", nullable = false, length = 32)
    private String resourceType;

    @Column(name = "resource_id", nullable = false)
    private Long resourceId;

    @Column(name = "version_number", nullable = false)
    private int versionNumber;

    @Column(nullable = false, length = 512)
    private String summary;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String snapshot;

    @Column(nullable = false, length = 128)
    private String actor;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
