package com.example.mockplatform.controller;

import com.example.mockplatform.dto.CacheGetResponse;
import com.example.mockplatform.dto.CacheSetRequest;
import com.example.mockplatform.entity.CacheEntry;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.CacheService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Cache routes are environment-scoped. Omitting {@code environment} uses the project default;
 * an unknown code is a 404 (same strict semantics as HTTP/Method rules).
 */
@RestController
@RequestMapping("/api/projects/{projectId}/cache")
public class CacheController {

    private final CacheService cacheService;
    private final ProjectGuard projectGuard;

    public CacheController(CacheService cacheService, ProjectGuard projectGuard) {
        this.cacheService = cacheService;
        this.projectGuard = projectGuard;
    }

    @GetMapping
    public List<CacheEntry> list(@PathVariable Long projectId,
                                 @RequestParam(required = false) String environment) {
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            return cacheService.list(projectId, environment);
        }
        return projectGuard.filterByAccessibleEnvironment(projectId,
                cacheService.list(projectId, null), CacheEntry::getEnvironmentId);
    }

    @GetMapping("/item")
    public CacheGetResponse get(@PathVariable Long projectId,
                                @RequestParam String key,
                                @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        if (key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        return cacheService.get(projectId, key, environment);
    }

    @PutMapping
    public CacheEntry set(@PathVariable Long projectId,
                          @Valid @RequestBody CacheSetRequest request,
                          @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        return cacheService.set(projectId, request, environment);
    }

    @DeleteMapping("/item")
    public Map<String, Object> delete(@PathVariable Long projectId,
                                      @RequestParam String key,
                                      @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        if (key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        return Map.of("deleted", cacheService.delete(projectId, key, environment));
    }

    @DeleteMapping
    public Map<String, Object> flush(@PathVariable Long projectId,
                                     @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        return Map.of("deleted", cacheService.flush(projectId, environment));
    }
}
