package com.example.mockplatform.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
     * Deprecated compatibility column. Token-based access was removed: the platform identifies
     * agents by project/environment configuration. The column is retained read-only so existing
     * databases remain rollback-safe and no historical value is destroyed.
     */
    @Deprecated
    @JsonIgnore
    @Column(name = "agent_token", length = 128, unique = true)
    private String agentToken;

    /** Deprecated alongside {@link #agentToken}; no code reads or writes it any more. */
    @Deprecated
    @JsonIgnore
    @Column(name = "agent_token_disabled", nullable = false, columnDefinition = "boolean default false")
    private boolean agentTokenDisabled = false;

    /**
     * Deprecated compatibility column for the former project-level mock token. Retained
     * read-only for rollback safety; /mock/** no longer validates any token.
     */
    @Deprecated
    @JsonIgnore
    @Column(name = "mock_token", length = 128, unique = true)
    private String mockToken;

    /** Optional collaboration webhook. Receives rule-change and expiry events as JSON. */
    @Column(name = "webhook_url", length = 1024)
    private String webhookUrl;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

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
