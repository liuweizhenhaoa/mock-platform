package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RuleTemplateVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RuleTemplateVersionRepository extends JpaRepository<RuleTemplateVersion, Long> {

    List<RuleTemplateVersion> findByTemplateIdOrderByVersionNumberDesc(Long templateId);

    Optional<RuleTemplateVersion> findFirstByTemplateIdOrderByVersionNumberDesc(Long templateId);

    void deleteByTemplateId(Long templateId);

    void deleteByProjectId(Long projectId);
}
