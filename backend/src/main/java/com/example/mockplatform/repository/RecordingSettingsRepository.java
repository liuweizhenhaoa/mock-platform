package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RecordingSettings;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface RecordingSettingsRepository extends JpaRepository<RecordingSettings, Long> {
    Optional<RecordingSettings> findByProjectIdAndEnvironmentId(Long projectId, Long environmentId);
}
