package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Explicit grant on one shared environment. Personal environments never have grants; their
 * access follows {@link Environment#getOwner()} and the project owner.
 */
@Entity
@Table(name = "environment_members",
        uniqueConstraints = @UniqueConstraint(name = "uk_environment_member",
                columnNames = {"environment_id", "username"}),
        indexes = @Index(name = "idx_environment_member_user", columnList = "username"))
@Getter
@Setter
@NoArgsConstructor
public class EnvironmentMember {

    public static final String PERMISSION_VIEW = "VIEW";
    public static final String PERMISSION_EDIT = "EDIT";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String username;

    @Column(nullable = false, length = 16)
    private String permission = PERMISSION_VIEW;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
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
