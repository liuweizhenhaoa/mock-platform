package com.example.mockplatform.service;

import com.example.mockplatform.dto.CacheGetResponse;
import com.example.mockplatform.dto.CacheSetRequest;
import com.example.mockplatform.entity.CacheEntry;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.repository.CacheEntryRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Cache entries are environment-scoped: the same key can hold different values per environment.
 * Omitting the environment uses the project default; an unknown code is a 404, never a fallback.
 */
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
    public List<CacheEntry> list(Long projectId, String environmentCode) {
        projectService.get(projectId);
        List<CacheEntry> source;
        if (environmentCode == null || environmentCode.isBlank()) {
            source = cacheRepository.findByProjectIdOrderByIdAsc(projectId);
        } else {
            Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
            source = cacheRepository.findByProjectIdAndEnvironmentIdOrderByIdAsc(projectId, environmentId);
        }
        List<CacheEntry> result = new ArrayList<>();
        Instant now = Instant.now();
        for (CacheEntry entry : source) {
            if (entry.getExpireAt() == null || entry.getExpireAt().isAfter(now)) {
                result.add(entry);
            }
        }
        return result;
    }

    @Transactional
    public CacheEntry set(Long projectId, CacheSetRequest request, String environmentCode) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        ProductionGuard.requireMockAllowed(environment, "缓存 Mock");
        String key = request.key().trim();
        CacheEntry entry = cacheRepository
                .findByProjectIdAndEnvironmentIdAndCacheKey(projectId, environment.getId(), key)
                .orElseGet(() -> {
                    CacheEntry created = new CacheEntry();
                    created.setProjectId(projectId);
                    created.setEnvironmentId(environment.getId());
                    created.setCacheKey(key);
                    return created;
                });
        entry.setValue(request.value());
        entry.setExpireAt(request.ttlSeconds() == null || request.ttlSeconds() <= 0
                ? null : Instant.now().plusSeconds(request.ttlSeconds()));
        CacheEntry saved = cacheRepository.save(entry);
        String safeValue = LogSanitizer.isSensitiveName(key) ? "***" : LogSanitizer.text(request.value());
        logService.record(projectId, environment.getCode(), "CACHE", "set " + key, true,
                null, null, null,
                "set key=" + key, null, "value=" + safeValue + ", ttl=" + request.ttlSeconds(),
                "ok", elapsedMsCeil(startedAt));
        return saved;
    }

    /**
     * Read-only peek used by the log-replay alternative path: reports the live entry (null when
     * missing or expired) without writing any log, so refusing a write replay can still show
     * "what this key looks like right now".
     */
    @Transactional(readOnly = true)
    public CacheEntry peek(Long projectId, String key, String environmentCode) {
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        CacheEntry entry = cacheRepository
                .findByProjectIdAndEnvironmentIdAndCacheKey(projectId, environment.getId(), key.trim())
                .orElse(null);
        if (entry == null || (entry.getExpireAt() != null && !entry.getExpireAt().isAfter(Instant.now()))) {
            return null;
        }
        return entry;
    }

    @Transactional
    public CacheGetResponse get(Long projectId, String key, String environmentCode) {

        long startedAt = System.nanoTime();
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        // In production a cached mock value must never be served; behave as a cache miss so the
        // application falls through to its real data source.
        if (environment.isProduction()) {
            return new CacheGetResponse(false, key.trim(), null, null);
        }
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository
                .findByProjectIdAndEnvironmentIdAndCacheKey(projectId, environment.getId(), normalizedKey)
                .orElse(null);
        if (entry == null) {
            logService.record(projectId, environment.getCode(), "CACHE", "get " + normalizedKey, false,
                    null, null, "KEY_NOT_FOUND",
                    "get key=" + normalizedKey, null, null,
                    "MISS", elapsedMsCeil(startedAt));
            return new CacheGetResponse(false, normalizedKey, null, null);
        }
        if (entry.getExpireAt() != null && !entry.getExpireAt().isAfter(Instant.now())) {
            cacheRepository.delete(entry);
            logService.record(projectId, environment.getCode(), "CACHE", "get " + normalizedKey, false,
                    null, null, "EXPIRED",
                    "get key=" + normalizedKey, null, null,
                    "MISS(expired)", elapsedMsCeil(startedAt));
            return new CacheGetResponse(false, normalizedKey, null, entry.getExpireAt());
        }
        logService.record(projectId, environment.getCode(), "CACHE", "get " + normalizedKey, true,
                null, null, null,
                "get key=" + normalizedKey, null, null,
                "HIT", elapsedMsCeil(startedAt));
        return new CacheGetResponse(true, normalizedKey, entry.getValue(), entry.getExpireAt());
    }

    @Transactional
    public boolean delete(Long projectId, String key, String environmentCode) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        String normalizedKey = key.trim();
        CacheEntry entry = cacheRepository
                .findByProjectIdAndEnvironmentIdAndCacheKey(projectId, environment.getId(), normalizedKey)
                .orElse(null);
        if (entry == null) {
            logService.record(projectId, environment.getCode(), "CACHE", "delete " + normalizedKey, false,
                    null, null, "KEY_NOT_FOUND",
                    "delete key=" + normalizedKey, null, null,
                    "0", elapsedMsCeil(startedAt));
            return false;
        }
        cacheRepository.delete(entry);
        logService.record(projectId, environment.getCode(), "CACHE", "delete " + normalizedKey, true,
                null, null, null,
                "delete key=" + normalizedKey, null, null,
                "1", elapsedMsCeil(startedAt));
        return true;
    }

    @Transactional
    public long flush(Long projectId, String environmentCode) {
        long startedAt = System.nanoTime();
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        long count = cacheRepository.countByProjectIdAndEnvironmentId(projectId, environment.getId());
        cacheRepository.deleteByProjectIdAndEnvironmentId(projectId, environment.getId());
        logService.record(projectId, environment.getCode(), "CACHE", "flush", true,
                null, null, null,
                "flush environment cache", null, null,
                "deleted=" + count, elapsedMsCeil(startedAt));
        return count;
    }

    // Compatibility overloads for internal callers (seed data, legacy clients) that predate
    // environment scoping: they act on the project default environment.

    public CacheEntry set(Long projectId, CacheSetRequest request) {
        return set(projectId, request, null);
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }
}
