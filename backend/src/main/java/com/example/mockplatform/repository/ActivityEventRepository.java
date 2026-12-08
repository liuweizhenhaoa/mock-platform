package com.example.mockplatform.repository;

import com.example.mockplatform.entity.ActivityEvent;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ActivityEventRepository extends JpaRepository<ActivityEvent, Long> {

    @Query("select e from ActivityEvent e where e.projectId = :projectId "
            + "and (:environment is null or e.environmentCode = :environment) "
            + "and (:actor is null or e.actor = :actor) "
            + "and (:action is null or e.action = :action) "
            + "and (:resourceType is null or e.resourceType = :resourceType) "
            + "order by e.id desc")
    Page<ActivityEvent> search(@Param("projectId") Long projectId,
                               @Param("environment") String environment,
                               @Param("actor") String actor,
                               @Param("action") String action,
                               @Param("resourceType") String resourceType,
                               Pageable pageable);

    @Query("select e from ActivityEvent e where e.projectId = :projectId "
            + "and e.environmentId in :environmentIds "
            + "and (:actor is null or e.actor = :actor) "
            + "and (:action is null or e.action = :action) "
            + "and (:resourceType is null or e.resourceType = :resourceType) "
            + "order by e.id desc")
    Page<ActivityEvent> searchScoped(@Param("projectId") Long projectId,
                                     @Param("environmentIds") java.util.List<Long> environmentIds,
                                     @Param("actor") String actor,
                                     @Param("action") String action,
                                     @Param("resourceType") String resourceType,
                                     Pageable pageable);

    void deleteByProjectId(Long projectId);

    java.util.Optional<ActivityEvent> findFirstByProjectIdAndEnvironmentIdAndActionOrderByIdDesc(
            Long projectId, Long environmentId, String action);
}
