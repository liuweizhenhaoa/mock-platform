package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "mock_method_rules", indexes = {
        @Index(name = "idx_method_rule_project", columnList = "project_id")
})
@Getter
@Setter
@NoArgsConstructor
public class MethodMockRule extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /**
     * Rules are strictly environment-scoped. Nullable only at the DB level so Hibernate can add
     * the column to a legacy non-empty table; SchemaMigrations backfills every row to the default
     * environment and then enforces NOT NULL.
     */
    @Column(name = "environment_id")
    private Long environmentId;

    @Column(nullable = false, length = 512)
    private String className;

    @Column(nullable = false, length = 256)
    private String methodName;

    /**
     * NONE / EQUALS / CONTAINS / REGEX
     */
    @Column(nullable = false, length = 16)
    private String argMatchType = "NONE";

    @Column(name = "arg_match_value", length = 1024)
    private String argMatchValue;

    @Lob
    @Column(name = "return_json", nullable = false)
    private String returnJson;

    @Column(nullable = false)
    private int priority = 0;

    @Column(nullable = false)
    private boolean enabled = true;

    /**
     * UNVERIFIED / VALID / INVALID. Existence validation is performed by the Java agent,
     * because only the target JVM can see its classpath. Saving a rule never waits for an agent.
     */
    // Nullable at the DB level so Hibernate can add this column to a non-empty existing table
    // (H2 rejects ADD COLUMN ... NOT NULL without a default). SchemaMigrations backfills legacy
    // rows to UNVERIFIED, and every new entity gets the default below.
    @Column(name = "validation_status", length = 16)
    private String validationStatus = "UNVERIFIED";

    /**
     * Agent-side result code: LOADED / CLASS_NOT_FOUND / METHOD_NOT_FOUND /
     * ARG_TYPE_MISMATCH / VALIDATION_ERROR.
     */
    @Column(name = "validation_code", length = 64)
    private String validationCode;

    @Column(name = "validation_message", length = 1024)
    private String validationMessage = "等待 Agent 校验";

    @Column(name = "validated_at")
    private Instant validatedAt;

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
        if (validationStatus == null || validationStatus.isBlank()) {
            validationStatus = "UNVERIFIED";
        }
        if (validationMessage == null) {
            validationMessage = "等待 Agent 校验";
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
