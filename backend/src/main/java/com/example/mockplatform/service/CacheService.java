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
        long startedAt = System.nanoTime();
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
        String safeValue = LogSanitizer.isSensitiveName(key) ? "***" : LogSanitizer.text(request.value());
        logService.record(projectId, "CACHE", "set " + key, true,
                null, null, null,
                "set key=" + key, null, "value=" + safeValue + ", ttl=" + request.ttlSeconds(),
                "ok", elapsedMsCeil(startedAt));
        return saved;
    }

    @Transactional
    public CacheGetResponse get(Long projectId, String key) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository.findByProjectIdAndCacheKey(projectId, normalizedKey).orElse(null);
        if (entry == null) {
            logService.record(projectId, "CACHE", "get " + normalizedKey, false,
                    null, null, "KEY_NOT_FOUND",
                    "get key=" + normalizedKey, null, null,
                    "MISS", elapsedMsCeil(startedAt));
            return new CacheGetResponse(false, normalizedKey, null, null);
        }
        if (entry.getExpireAt() != null && !entry.getExpireAt().isAfter(Instant.now())) {
            cacheRepository.delete(entry);
            logService.record(projectId, "CACHE", "get " + normalizedKey, false,
                    null, null, "EXPIRED",
                    "get key=" + normalizedKey, null, null,
                    "MISS(expired)", elapsedMsCeil(startedAt));
            return new CacheGetResponse(false, normalizedKey, null, entry.getExpireAt());
        }
        logService.record(projectId, "CACHE", "get " + normalizedKey, true,
                null, null, null,
                "get key=" + normalizedKey, null, null,
                "HIT", elapsedMsCeil(startedAt));
        return new CacheGetResponse(true, normalizedKey, entry.getValue(), entry.getExpireAt());
    }

    @Transactional
    public boolean delete(Long projectId, String key) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository.findByProjectIdAndCacheKey(projectId, normalizedKey).orElse(null);
        if (entry == null) {
            logService.record(projectId, "CACHE", "delete " + normalizedKey, false,
                    null, null, "KEY_NOT_FOUND",
                    "delete key=" + normalizedKey, null, null,
                    "0", elapsedMsCeil(startedAt));
            return false;
        }
        cacheRepository.delete(entry);
        logService.record(projectId, "CACHE", "delete " + normalizedKey, true,
                null, null, null,
                "delete key=" + normalizedKey, null, null,
                "1", elapsedMsCeil(startedAt));
        return true;
    }

    @Transactional
    public long flush(Long projectId) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        long count = cacheRepository.countByProjectId(projectId);
        cacheRepository.deleteByProjectId(projectId);
        logService.record(projectId, "CACHE", "flush", true,
                null, null, null,
                "flush project cache", null, null,
                "deleted=" + count, elapsedMsCeil(startedAt));
        return count;
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }
}
