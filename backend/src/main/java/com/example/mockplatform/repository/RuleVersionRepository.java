package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RuleVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RuleVersionRepository extends JpaRepository<RuleVersion, Long> {

    List<RuleVersion> findByResourceTypeAndResourceIdOrderByVersionNumberDesc(String resourceType, Long resourceId);

    Optional<RuleVersion> findFirstByResourceTypeAndResourceIdOrderByVersionNumberDesc(String resourceType,
                                                                                        Long resourceId);

    Optional<RuleVersion> findFirstByResourceTypeAndResourceIdAndVersionNumberLessThanOrderByVersionNumberDesc(
            String resourceType, Long resourceId, int versionNumber);

    List<RuleVersion> findByProjectIdOrderByIdDesc(Long projectId);

    void deleteByProjectId(Long projectId);
}
