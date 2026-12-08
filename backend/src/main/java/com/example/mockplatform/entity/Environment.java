package com.example.mockplatform.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
     * Login name responsible for this environment. Null means "the project owner" so legacy rows
     * keep working after the column is added.
     */
    @Column(length = 128)
    private String owner;

    /**
     * SHARED environments are visible to project members; PRIVATE is the personal
     * {@code dev-{user}} environment and is only visible to its owner and the project owner.
     */
    @Column(nullable = false, length = 16, columnDefinition = "varchar(16) default 'SHARED'")
    private String visibility = "SHARED";

    /** Effective permission of the current user, filled by the controller for API responses. */
    @Transient
    private String access;

    /**
     * Deprecated compatibility column. Token-based /mock access was removed; the environment is
     * selected solely by {@code X-Mock-Env}. Retained read-only so existing databases stay
     * rollback-safe and historical values are not destroyed.
     */
    @Deprecated
    @JsonIgnore
    @Column(name = "mock_token", length = 128)
    private String mockToken;

    /** Deprecated alongside {@link #mockToken}; no code reads or writes it any more. */
    @Deprecated
    @JsonIgnore
    @Column(name = "mock_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean mockTokenDisabled = false;

    @Deprecated
    @Column(name = "mock_token_updated_at")
    private Instant mockTokenUpdatedAt;

    /**
     * Deprecated compatibility column for the former environment agent token. Agent reports are
     * now identified by the configured project/environment without any credential.
     */
    @Deprecated
    @JsonIgnore
    @Column(name = "agent_token", length = 128)
    private String agentToken;

    @Deprecated
    @JsonIgnore
    @Column(name = "agent_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean agentTokenDisabled = false;

    @Deprecated
    @Column(name = "agent_token_updated_at")
    private Instant agentTokenUpdatedAt;

    @JsonProperty("personal")
    public boolean isPersonal() {
        return "PRIVATE".equals(visibility);
    }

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
