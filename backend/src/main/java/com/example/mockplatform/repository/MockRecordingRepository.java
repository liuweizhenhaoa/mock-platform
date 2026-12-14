package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MockRecording;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface MockRecordingRepository extends JpaRepository<MockRecording, Long> {
    List<MockRecording> findByProjectIdAndEnvironmentIdOrderByRecordedAtDescIdDesc(
            Long projectId, Long environmentId);

    List<MockRecording> findByProjectIdAndEnvironmentIdOrderByRecordedAtAscIdAsc(
            Long projectId, Long environmentId);

    long countByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    void deleteByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    long deleteByExpiresAtBefore(Instant cutoff);
}
