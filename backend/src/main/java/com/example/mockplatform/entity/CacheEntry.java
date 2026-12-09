package com.example.mockplatform.entity;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "cache_entries",
        uniqueConstraints = @UniqueConstraint(name = "uk_cache_project_env_key",
                columnNames = {"project_id", "environment_id", "cache_key"}))
@Getter
@Setter
@NoArgsConstructor
public class CacheEntry extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** Cache keys are isolated per environment; never null after migration. */
    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(name = "cache_key", nullable = false, length = 512)
    private String cacheKey;

    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "cache_value", nullable = false, length = Integer.MAX_VALUE, columnDefinition = "text")
    private String value;

    @Column(name = "expire_at")
    private Instant expireAt;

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
