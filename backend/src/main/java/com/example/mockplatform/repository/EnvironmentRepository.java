package com.example.mockplatform.repository;

import com.example.mockplatform.entity.Environment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface EnvironmentRepository extends JpaRepository<Environment, Long> {
    List<Environment> findByProjectIdOrderByIdAsc(Long projectId);

    void deleteByProjectId(Long projectId);

    boolean existsByProjectIdAndCode(Long projectId, String code);
}
