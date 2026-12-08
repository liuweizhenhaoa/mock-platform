package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RuleTemplate;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RuleTemplateRepository extends JpaRepository<RuleTemplate, Long> {

    List<RuleTemplate> findByProjectIdOrderByIdDesc(Long projectId);

    boolean existsByProjectIdAndResourceTypeAndNameIgnoreCase(Long projectId, String resourceType, String name);

    boolean existsByProjectIdAndResourceTypeAndNameIgnoreCaseAndIdNot(
            Long projectId, String resourceType, String name, Long id);

    Optional<RuleTemplate> findFirstByProjectIdAndResourceTypeAndNameIgnoreCase(
            Long projectId, String resourceType, String name);

    void deleteByProjectId(Long projectId);
}
