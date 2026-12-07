package com.example.mockplatform.repository;

import com.example.mockplatform.entity.HttpMockRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;

public interface HttpMockRuleRepository extends JpaRepository<HttpMockRule, Long> {
    List<HttpMockRule> findByProjectIdOrderByPriorityDescIdAsc(Long projectId);

    List<HttpMockRule> findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(Long projectId);

    List<HttpMockRule> findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(Long projectId, Long environmentId);

    List<HttpMockRule> findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
            Long projectId, Long environmentId);

    void deleteByProjectId(Long projectId);

    List<HttpMockRule> findByEnabledTrueAndExpiresAtBefore(Instant cutoff);

    long countByProjectId(Long projectId);

    long countByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    long countByEnvironmentId(Long environmentId);
}
