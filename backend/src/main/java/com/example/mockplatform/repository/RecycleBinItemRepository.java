package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RecycleBinItem;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RecycleBinItemRepository extends JpaRepository<RecycleBinItem, Long> {

    List<RecycleBinItem> findByProjectIdAndRestoredFalseOrderByDeletedAtDesc(Long projectId);

    Optional<RecycleBinItem> findByResourceTypeAndResourceIdAndRestoredFalse(String resourceType, Long resourceId);

    List<RecycleBinItem> findByRestoredFalseAndExpiresAtBefore(Instant cutoff);

    void deleteByProjectId(Long projectId);
}
