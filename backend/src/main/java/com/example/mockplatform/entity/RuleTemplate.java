package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Reusable rule configuration owned by a project. Payload is the same JSON shape the create API
 * accepts (minus environment / expiry) so applying a template is a plain form prefill.
 */
@Entity
@Table(name = "rule_templates", indexes = {
        @Index(name = "idx_rule_template_project", columnList = "project_id, resource_type")
})
@Getter
@Setter
@NoArgsConstructor
public class RuleTemplate extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(name = "resource_type", nullable = false, length = 16)
    private String resourceType;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String payload;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void stampCreatedAt() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
