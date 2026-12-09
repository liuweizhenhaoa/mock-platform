package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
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

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "return_json", nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String returnJson;

    /**
     * Optional agent targeting. Empty means every agent in the environment. targetIps matches the
     * agent JVM's TCP peer address as seen by the platform; targetAgentIds matches the stable
     * logical agentId. Both are comma/space separated lists.
     */
    @Column(name = "target_ips", length = 1024)
    private String targetIps;

    @Column(name = "target_agent_ids", length = 2048)
    private String targetAgentIds;

    @Column(nullable = false)
    private int priority = 0;

    @Column(nullable = false)
    private boolean enabled = true;

    /** Optional validity end; null is permanent. Expiry disables the rule, it is never deleted. */
    @Column(name = "expires_at")
    private Instant expiresAt;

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
    private String validationMessage = "等待探针校验";

    @Column(name = "validated_at")
    private Instant validatedAt;

    /**
     * MANUAL / ANNOTATION. Annotation rules are drafts discovered by a Java agent; manual rules
     * are created in the UI or imported.
     */
    @Column(length = 16)
    private String source = "MANUAL";

    /**
     * Reporter identity for annotation discovery. This is the agent instance that most recently
     * reported the annotation, never a guessed platform user.
     */
    @Column(name = "agent_id", length = 128)
    private String agentId;

    /**
     * Canonical comma-separated parameter type names, for example
     * {@code java.lang.String,int}. Empty means "any overload" (legacy/manual rules).
     */
    @Column(name = "param_types", length = 1024)
    private String paramTypes;

    @Column(name = "method_signature", length = 1536)
    private String methodSignature;

    @Column(name = "return_type", length = 512)
    private String returnType;

    /**
     * ACTIVE / ORPHANED / CONFLICT. Only annotation-sourced rules (or a manual rule linked to a
     * conflicting annotation) carry a state.
     */
    @Column(name = "annotation_state", length = 16)
    private String annotationState;

    /** True after a human reviewed the draft and confirmed its return value. */
    @Column(name = "annotation_confirmed")
    private Boolean annotationConfirmed;

    /** True when the annotation itself supplied a JSON return value. */
    @Column(name = "annotation_value_provided")
    private Boolean annotationValueProvided;

    /**
     * Stable logical key of the most recent report:
     * {@code agentId|projectId|environmentId|class#method(paramTypes)}.
     */
    @Column(name = "annotation_key", length = 1024)
    private String annotationKey;

    @Column(name = "last_reported_at")
    private Instant lastReportedAt;

    @Column(name = "orphaned_at")
    private Instant orphanedAt;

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
            validationMessage = "等待探针校验";
        }
        if (source == null || source.isBlank()) {
            source = "MANUAL";
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
