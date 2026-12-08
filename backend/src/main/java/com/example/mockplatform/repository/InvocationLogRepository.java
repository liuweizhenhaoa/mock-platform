package com.example.mockplatform.repository;

import com.example.mockplatform.entity.InvocationLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;

public interface InvocationLogRepository extends JpaRepository<InvocationLog, Long> {

    @Query("select l from InvocationLog l where l.projectId = :projectId "
            + "and (:type is null or l.type = :type) "
            + "and (:matched is null or l.matched = :matched) "
            + "and (:environment is null or l.environment = :environment) "
            + "and (:traceId is null or l.traceId = :traceId)")
    Page<InvocationLog> search(@Param("projectId") Long projectId,
                               @Param("type") String type,
                               @Param("matched") Boolean matched,
                               @Param("environment") String environment,
                               @Param("traceId") String traceId,
                               Pageable pageable);

    @Query("select l from InvocationLog l where l.projectId = :projectId "
            + "and (:type is null or l.type = :type) "
            + "and (:matched is null or l.matched = :matched) "
            + "and l.environment in :environments "
            + "and (:traceId is null or l.traceId = :traceId)")
    Page<InvocationLog> searchScoped(@Param("projectId") Long projectId,
                                     @Param("type") String type,
                                     @Param("matched") Boolean matched,
                                     @Param("environments") List<String> environments,
                                     @Param("traceId") String traceId,
                                     Pageable pageable);
    Page<InvocationLog> findByProjectId(Long projectId, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndType(Long projectId, String type, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndMatched(Long projectId, boolean matched, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndTypeAndMatched(Long projectId, String type, boolean matched,
                                                         Pageable pageable);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);

    long countByProjectIdAndMatchedTrue(Long projectId);

    long countByProjectIdAndEnvironment(Long projectId, String environment);

    long countByProjectIdAndEnvironmentAndMatchedTrue(Long projectId, String environment);

    @Query("select l.ruleId, max(l.createdAt) from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.environment = :environment "
            + "and l.ruleId is not null group by l.ruleId")
    List<Object[]> lastHitByRule(@Param("projectId") Long projectId,
                                 @Param("type") String type,
                                 @Param("environment") String environment);
}
