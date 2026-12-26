package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Entity
@Table(name = "scenario_sessions", uniqueConstraints = @UniqueConstraint(
        columnNames = {"environment_id", "actor", "slot"}))
@Getter
@Setter
@NoArgsConstructor
public class ScenarioSession {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String actor;

    @Column(nullable = false, length = 64)
    private String slot;

    @Column(nullable = false, unique = true, length = 36)
    private String token;

    @Column(nullable = false)
    private Instant expiresAt;

    @Column(nullable = false, columnDefinition = "text")
    private String snapshot;

    @Column(nullable = false, columnDefinition = "text")
    private String compiledRules;
}
