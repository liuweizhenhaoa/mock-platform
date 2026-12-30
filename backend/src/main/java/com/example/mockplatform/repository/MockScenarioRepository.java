package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MockScenario;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface MockScenarioRepository extends JpaRepository<MockScenario, Long> {

    List<MockScenario> findByProjectIdAndEnvironmentIdOrderByIdAsc(Long projectId, Long environmentId);

    List<MockScenario> findByProjectIdOrderByIdDesc(Long projectId);

    Optional<MockScenario> findByIdAndProjectId(Long id, Long projectId);
}
