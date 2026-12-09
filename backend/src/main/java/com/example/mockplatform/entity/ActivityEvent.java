package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Project/environment scoped collaboration feed. This is the in-app notification stream and
 * also the source of webhook payloads. It deliberately stores no credentials.
 */
@Entity
@Table(name = "activity_events", indexes = {
        @Index(name = "idx_activity_project", columnList = "project_id, id"),
        @Index(name = "idx_activity_env", columnList = "environment_code")
})
@Getter
@Setter
@NoArgsConstructor
public class ActivityEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id")
    private Long environmentId;

    @Column(name = "environment_code", length = 64)
    private String environmentCode;

    @Column(nullable = false, length = 128)
    private String actor;

    /** CREATED / UPDATED / ENABLED / DISABLED / EXPIRED / DELETED / RESTORED / ROLLED_BACK / REQUESTED_DISABLE / EMERGENCY_STOP */
    @Column(nullable = false, length = 32)
    private String action;

    /** HTTP_RULE / METHOD_RULE / MQ_RULE */
    @Column(name = "resource_type", nullable = false, length = 32)
    private String resourceType;

    @Column(name = "resource_id")
    private Long resourceId;

    @Column(name = "resource_name", length = 256)
    private String resourceName;

    @Column(nullable = false, length = 1024)
    private String summary;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = Integer.MAX_VALUE, columnDefinition = "text")
    private String detail;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @PrePersist
    void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }
}
