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
     * Token bound to this environment. /mock requests may use it only with a matching
     * {@code X-Mock-Env} (or no header when this is the default environment). Full values are
     * never listed; only the explicit owner-only token endpoint reveals them.
     */
    @JsonIgnore
    @Column(name = "mock_token", length = 128)
    private String mockToken;

    /** Revoked environment tokens fail immediately; rotating issues a new token and re-enables. */
    @JsonIgnore
    @Column(name = "mock_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean mockTokenDisabled = false;

    @Column(name = "mock_token_updated_at")
    private Instant mockTokenUpdatedAt;

    /**
     * Token bound to this environment for the Java agent. Reports are accepted only for the
     * environment owning the token; the legacy project token keeps working for every environment
     * during the compatibility window (see {@code mock.legacy-agent-token-compat}).
     */
    @JsonIgnore
    @Column(name = "agent_token", length = 128)
    private String agentToken;

    @JsonIgnore
    @Column(name = "agent_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean agentTokenDisabled = false;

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

    @JsonProperty("mockTokenMasked")
    public String getMockTokenMasked() {
        if (mockToken == null || mockToken.isBlank()) {
            return null;
        }
        if (mockToken.length() <= 4) {
            return "****";
        }
        return "****" + mockToken.substring(mockToken.length() - 4);
    }

    @JsonProperty("mockTokenEnabled")
    public boolean isMockTokenEnabled() {
        return mockToken != null && !mockToken.isBlank() && !mockTokenDisabled;
    }

    @JsonProperty("agentTokenMasked")
    public String getAgentTokenMasked() {
        if (agentToken == null || agentToken.isBlank()) {
            return null;
        }
        if (agentToken.length() <= 4) {
            return "****";
        }
        return "****" + agentToken.substring(agentToken.length() - 4);
    }

    @JsonProperty("agentTokenEnabled")
    public boolean isAgentTokenEnabled() {
        return agentToken != null && !agentToken.isBlank() && !agentTokenDisabled;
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
