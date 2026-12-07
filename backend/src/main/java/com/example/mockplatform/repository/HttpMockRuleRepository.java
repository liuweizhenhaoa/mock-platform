package com.example.mockplatform.repository;

import com.example.mockplatform.entity.HttpMockRule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface HttpMockRuleRepository extends JpaRepository<HttpMockRule, Long> {
    List<HttpMockRule> findByProjectIdOrderByPriorityDescIdAsc(Long projectId);

    List<HttpMockRule> findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(Long projectId);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);
}
