package com.example.mockplatform.repository;

import com.example.mockplatform.entity.InvocationLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface InvocationLogRepository extends JpaRepository<InvocationLog, Long> {
    Page<InvocationLog> findByProjectId(Long projectId, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndType(Long projectId, String type, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndMatched(Long projectId, boolean matched, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndTypeAndMatched(Long projectId, String type, boolean matched,
                                                         Pageable pageable);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);

    long countByProjectIdAndMatchedTrue(Long projectId);
}
