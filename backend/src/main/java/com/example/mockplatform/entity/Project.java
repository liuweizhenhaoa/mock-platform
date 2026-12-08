package com.example.mockplatform.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Entity
@Table(name = "projects", uniqueConstraints = @UniqueConstraint(name = "uk_project_code", columnNames = "code"))
@Getter
@Setter
@NoArgsConstructor
public class Project extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String code;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    /**
     * Login name of the owning user; no-login mode uses the fixed local identity.
     */
    @Column(length = 128)
    private String owner;

    /** Effective project role of the current user (ADMIN/OWNER/EDITOR/VIEWER). */
    @Transient
    private String access;

    /**
     * Per-project token used by the Java agent (X-Agent-Token header or ?token=).
     */
    @Column(name = "agent_token", length = 128, unique = true)
    private String agentToken;

    /**
     * When true the agent token is revoked (/api/agent/** returns 401) until rotated or re-enabled.
     */
    @Column(name = "agent_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean agentTokenDisabled = false;

    /**
     * Per-project token required by /mock/** when the platform is exposed beyond loopback
     * (or when mock.require-token=true). Sent as X-Mock-Token header or ?token=.
     */
    @Column(name = "mock_token", length = 128, unique = true)
    private String mockToken;

    /** Optional collaboration webhook. Receives rule-change and expiry events as JSON. */
    @Column(name = "webhook_url", length = 1024)
    private String webhookUrl;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    private Instant updatedAt;

    /**
     * Full token values are never serialized. Use GET /api/projects/{id}/tokens.
     */
    @JsonIgnore
    public String getAgentToken() {
        return agentToken;
    }

    @JsonIgnore
    public String getMockToken() {
        return mockToken;
    }

    @JsonProperty("agentTokenMasked")
    public String getAgentTokenMasked() {
        return maskToken(agentToken);
    }

    @JsonProperty("mockTokenMasked")
    public String getMockTokenMasked() {
        return maskToken(mockToken);
    }

    @JsonProperty("agentTokenEnabled")
    public boolean isAgentTokenEnabled() {
        return !agentTokenDisabled;
    }

    /**
     * Project-level mock tokens are kept during the compatibility period only. They are accepted
     * exclusively for the default environment; new integrations must use the environment token.
     */
    @JsonProperty("mockTokenDeprecated")
    public boolean isMockTokenDeprecated() {
        return mockToken != null && !mockToken.isBlank();
    }

    @JsonProperty("mockTokenScope")
    public String getMockTokenScope() {
        return "default";
    }

    /**
     * Project-level agent tokens are kept during the compatibility period only. They are still
     * accepted for every environment, so new integrations should use the environment token.
     */
    @JsonProperty("agentTokenDeprecated")
    public boolean isAgentTokenDeprecated() {
        return agentToken != null && !agentToken.isBlank();
    }

    @JsonProperty("agentTokenScope")
    public String getAgentTokenScope() {
        return "all";
    }

    private static String maskToken(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        if (token.length() <= 4) {
            return "****";
        }
        return "****" + token.substring(token.length() - 4);
    }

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
