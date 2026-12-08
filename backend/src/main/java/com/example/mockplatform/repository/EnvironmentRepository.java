package com.example.mockplatform.repository;

import com.example.mockplatform.entity.Environment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EnvironmentRepository extends JpaRepository<Environment, Long> {
    List<Environment> findByProjectIdOrderByIdAsc(Long projectId);

    void deleteByProjectId(Long projectId);

    boolean existsByProjectIdAndCode(Long projectId, String code);

    Optional<Environment> findByProjectIdAndCode(Long projectId, String code);

    List<Environment> findByProjectIdAndIsDefaultTrue(Long projectId);

    Optional<Environment> findFirstByProjectIdAndOwnerAndVisibility(Long projectId, String owner, String visibility);
}
