package com.example.mockplatform.repository;

import com.example.mockplatform.entity.MethodMockRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface MethodMockRuleRepository extends JpaRepository<MethodMockRule, Long> {
    List<MethodMockRule> findByProjectIdOrderByPriorityDescIdAsc(Long projectId);

    List<MethodMockRule> findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(Long projectId);

    List<MethodMockRule> findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(Long projectId, Long environmentId);

    List<MethodMockRule> findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
            Long projectId, Long environmentId);

    Optional<MethodMockRule> findFirstByProjectIdAndEnvironmentIdAndClassNameAndMethodNameAndParamTypesAndSourceOrderByIdAsc(
            Long projectId, Long environmentId, String className, String methodName,
            String paramTypes, String source);

    Optional<MethodMockRule> findFirstByProjectIdAndEnvironmentIdAndClassNameAndMethodNameAndSourceOrderByIdAsc(
            Long projectId, Long environmentId, String className, String methodName, String source);

    List<MethodMockRule> findByProjectIdAndEnvironmentIdAndAnnotationStateAndAgentId(
            Long projectId, Long environmentId, String annotationState, String agentId);

    void deleteByProjectId(Long projectId);

    List<MethodMockRule> findByEnabledTrueAndExpiresAtBefore(Instant cutoff);

    long countByProjectId(Long projectId);

    long countByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    long countByEnvironmentId(Long environmentId);
}
