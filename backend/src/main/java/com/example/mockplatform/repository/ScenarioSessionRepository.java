package com.example.mockplatform.repository;

import com.example.mockplatform.entity.ScenarioSession;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

public interface ScenarioSessionRepository extends JpaRepository<ScenarioSession, Long> {
    Optional<ScenarioSession> findByEnvironmentIdAndActorAndSlot(Long env, String actor, String slot);

    Optional<ScenarioSession> findByEnvironmentIdAndToken(Long env, String token);
}
