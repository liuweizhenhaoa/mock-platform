package com.example.mockplatform.repository;

import com.example.mockplatform.entity.OpenApiContractSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface OpenApiContractSnapshotRepository extends JpaRepository<OpenApiContractSnapshot, Long> {

    Optional<OpenApiContractSnapshot> findByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    void deleteByProjectIdAndEnvironmentId(Long projectId, Long environmentId);
}
