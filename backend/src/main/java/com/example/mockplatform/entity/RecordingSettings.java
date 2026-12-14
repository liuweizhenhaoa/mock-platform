package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * Per-environment recording switch. The probe must also run with its local
 * {@code recordEnabled=true}; this row can only pause or resume an opted-in probe.
 */
@Entity
@Table(name = "mock_recording_settings",
        uniqueConstraints = @UniqueConstraint(name = "uk_recording_settings_env",
                columnNames = {"project_id", "environment_id"}))
@Getter
@Setter
@NoArgsConstructor
public class RecordingSettings {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false)
    private boolean enabled;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
