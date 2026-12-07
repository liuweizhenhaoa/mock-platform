package com.example.mockplatform.entity;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Project-scoped environment. The {@code code} is immutable after creation and is the only
 * value accepted by {@code X-Mock-Env}; the display {@code name} can be changed freely.
 */
@Entity
@Table(name = "mock_environments",
        uniqueConstraints = @UniqueConstraint(name = "uk_env_project_code", columnNames = {"project_id", "code"}))
@Getter
@Setter
@NoArgsConstructor
public class Environment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(nullable = false, length = 64)
    private String code;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    /**
     * Exactly one environment per project is the default. It is created automatically, cannot
     * be deleted, and is used when a request omits {@code X-Mock-Env}.
     */
    @Column(name = "is_default", columnDefinition = "boolean default false")
    private boolean isDefault = false;

    @JsonProperty("isDefault")
    public boolean isDefault() {
        return isDefault;
    }

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    // Nullable at the DB level so Hibernate can add the column to a non-empty legacy table.
    @Column(name = "updated_at")
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
