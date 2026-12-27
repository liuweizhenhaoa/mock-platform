package com.example.mockplatform.repository;

import com.example.mockplatform.entity.ActivityEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface ActivityEventRepository extends JpaRepository<ActivityEvent, Long>,
        JpaSpecificationExecutor<ActivityEvent> {

    void deleteByProjectId(Long projectId);

    java.util.Optional<ActivityEvent> findFirstByProjectIdAndEnvironmentIdAndActionOrderByIdDesc(
            Long projectId, Long environmentId, String action);

    java.util.List<ActivityEvent> findByProjectIdAndActionOrderByIdAsc(Long projectId, String action);
}
