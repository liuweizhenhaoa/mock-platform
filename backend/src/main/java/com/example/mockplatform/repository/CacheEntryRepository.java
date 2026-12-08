package com.example.mockplatform.repository;

import com.example.mockplatform.entity.CacheEntry;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CacheEntryRepository extends JpaRepository<CacheEntry, Long> {
    Optional<CacheEntry> findByProjectIdAndCacheKey(Long projectId, String cacheKey);

    Optional<CacheEntry> findByProjectIdAndEnvironmentIdAndCacheKey(
            Long projectId, Long environmentId, String cacheKey);

    List<CacheEntry> findByProjectIdOrderByIdAsc(Long projectId);

    List<CacheEntry> findByProjectIdAndEnvironmentIdOrderByIdAsc(Long projectId, Long environmentId);

    void deleteByProjectIdAndCacheKey(Long projectId, String cacheKey);

    void deleteByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    void deleteByProjectId(Long projectId);

    long countByProjectId(Long projectId);

    long countByProjectIdAndEnvironmentId(Long projectId, Long environmentId);

    long countByEnvironmentId(Long environmentId);
}
