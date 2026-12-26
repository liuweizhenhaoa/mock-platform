package com.example.mockplatform.repository;

import com.example.mockplatform.entity.HttpScenario;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface HttpScenarioRepository extends JpaRepository<HttpScenario, Long> {
    List<HttpScenario> findByEnvironmentIdAndActorOrderByCode(Long env, String actor);

    Optional<HttpScenario> findByEnvironmentIdAndActorAndCode(Long env, String actor, String code);
}
