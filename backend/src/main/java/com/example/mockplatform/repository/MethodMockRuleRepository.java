package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MethodMockRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface MethodMockRuleRepository extends JpaRepository<MethodMockRule, Long> {
    List<MethodMockRule> findByProjectIdOrderByPriorityDescIdAsc(Long projectId);

    List<MethodMockRule> findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(Long projectId);

    List<MethodMockRule> findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(Long projectId, Long environmentId);

    List<MethodMockRule> findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
            Long projectId, Long environmentId);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);

    long countByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    long countByEnvironmentId(Long environmentId);
}
