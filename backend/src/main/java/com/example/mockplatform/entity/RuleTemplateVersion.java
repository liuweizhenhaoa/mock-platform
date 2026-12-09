package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Immutable snapshot of a rule template. Every create/update stores one row so template changes
 * can be reviewed later; payload is configuration JSON only and never contains credentials.
 */
@Entity
@Table(name = "rule_template_versions", indexes = {
        @Index(name = "idx_template_version_template", columnList = "template_id, version_number"),
        @Index(name = "idx_template_version_project", columnList = "project_id")
}, uniqueConstraints = @UniqueConstraint(name = "uk_template_version_number",
        columnNames = {"template_id", "version_number"}))
@Getter
@Setter
@NoArgsConstructor
public class RuleTemplateVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "template_id", nullable = false)
    private Long templateId;

    @Column(name = "version_number", nullable = false)
    private int versionNumber;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(name = "resource_type", nullable = false, length = 16)
    private String resourceType;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String payload;

    @Column(nullable = false, length = 512)
    private String summary;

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
