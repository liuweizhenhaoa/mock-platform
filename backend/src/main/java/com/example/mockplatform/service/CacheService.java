package com.example.mockplatform.service;

import com.example.mockplatform.dto.CacheGetResponse;
import com.example.mockplatform.dto.CacheSetRequest;
import com.example.mockplatform.entity.CacheEntry;
import com.example.mockplatform.repository.CacheEntryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Service
public class CacheService {

    private final CacheEntryRepository cacheRepository;
    private final ProjectService projectService;
    private final LogService logService;

    public CacheService(CacheEntryRepository cacheRepository,
                        ProjectService projectService,
                        LogService logService) {
        this.cacheRepository = cacheRepository;
        this.projectService = projectService;
        this.logService = logService;
    }

    @Transactional(readOnly = true)
    public List<CacheEntry> list(Long projectId) {
        projectService.get(projectId);
        List<CacheEntry> result = new ArrayList<>();
        Instant now = Instant.now();
        for (CacheEntry entry : cacheRepository.findByProjectIdOrderByIdAsc(projectId)) {
            if (entry.getExpireAt() == null || entry.getExpireAt().isAfter(now)) {
                result.add(entry);
            }
        }
        return result;
    }

    @Transactional
    public CacheEntry set(Long projectId, CacheSetRequest request) {
        projectService.get(projectId);
        String key = request.key().trim();
        CacheEntry entry = cacheRepository.findByProjectIdAndCacheKey(projectId, key).orElseGet(() -> {
            CacheEntry created = new CacheEntry();
            created.setProjectId(projectId);
            created.setCacheKey(key);
            return created;
        });
        entry.setValue(request.value());
        entry.setExpireAt(request.ttlSeconds() == null || request.ttlSeconds() <= 0
                ? null : Instant.now().plusSeconds(request.ttlSeconds()));
        CacheEntry saved = cacheRepository.save(entry);
        logService.record(projectId, "CACHE", "set " + key, true,
                "value=" + request.value() + ", ttl=" + request.ttlSeconds(), "ok", 0);
        return saved;
    }

    @Transactional
    public CacheGetResponse get(Long projectId, String key) {
        projectService.get(projectId);
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository.findByProjectIdAndCacheKey(projectId, normalizedKey).orElse(null);
        if (entry == null) {
            logService.record(projectId, "CACHE", "get " + normalizedKey, false, "key not found", "MISS", 0);
            return new CacheGetResponse(false, normalizedKey, null, null);
        }
        if (entry.getExpireAt() != null && !entry.getExpireAt().isAfter(Instant.now())) {
            cacheRepository.delete(entry);
            logService.record(projectId, "CACHE", "get " + normalizedKey, false, "key expired", "MISS(expired)", 0);
            return new CacheGetResponse(false, normalizedKey, null, entry.getExpireAt());
        }
        logService.record(projectId, "CACHE", "get " + normalizedKey, true, "key found", "HIT", 0);
        return new CacheGetResponse(true, normalizedKey, entry.getValue(), entry.getExpireAt());
    }

    @Transactional
    public boolean delete(Long projectId, String key) {
        projectService.get(projectId);
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository.findByProjectIdAndCacheKey(projectId, normalizedKey).orElse(null);
        if (entry == null) {
            logService.record(projectId, "CACHE", "delete " + normalizedKey, false, "key not found", "0", 0);
            return false;
        }
        cacheRepository.delete(entry);
        logService.record(projectId, "CACHE", "delete " + normalizedKey, true, "key deleted", "1", 0);
        return true;
    }

    @Transactional
    public long flush(Long projectId) {
        projectService.get(projectId);
        long count = cacheRepository.countByProjectId(projectId);
        cacheRepository.deleteByProjectId(projectId);
        logService.record(projectId, "CACHE", "flush", true, "flush project cache", "deleted=" + count, 0);
        return count;
    }
}
