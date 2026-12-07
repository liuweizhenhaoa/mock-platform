package com.example.mockplatform.repository;

import com.example.mockplatform.entity.CacheEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CacheEntryRepository extends JpaRepository<CacheEntry, Long> {
    Optional<CacheEntry> findByProjectIdAndCacheKey(Long projectId, String cacheKey);

    List<CacheEntry> findByProjectIdOrderByIdAsc(Long projectId);

    void deleteByProjectIdAndCacheKey(Long projectId, String cacheKey);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);
}
