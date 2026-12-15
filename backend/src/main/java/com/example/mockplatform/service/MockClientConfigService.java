package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.MockClientConfigView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Aggregates enabled HTTP rule paths for the frontend mock client. This endpoint is a coarse
 * path hint only: actual matching (method, headers, body, source IP) still happens in
 * {@link HttpMockService} when the rewritten request reaches {@code /mock/**}.
 */
@Service
public class MockClientConfigService {

    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final HttpMockRuleRepository ruleRepository;

    public MockClientConfigService(ProjectRepository projectRepository,
                                   ProjectService projectService,
                                   HttpMockRuleRepository ruleRepository) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.ruleRepository = ruleRepository;
    }

    @Transactional(readOnly = true)
    public MockClientConfigView config(String projectCode, String envCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing project code");
        }
        Project project = projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException(
                        "Project code '" + projectCode + "' not found"));
        Environment environment = projectService.resolveEnvironment(project.getId(), envCode);
        if (environment.isProduction()) {
            // Production must never hand out mock paths, even if legacy rules still exist there.
            return new MockClientConfigView(false, project.getCode(), environment.getCode(),
                    List.of(), List.of());
        }

        Instant now = Instant.now();
        Set<String> paths = new TreeSet<>();
        Set<String> patterns = new TreeSet<>();
        ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId())
                .stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .map(rule -> rule.getPath() == null ? "" : rule.getPath().trim())
                .filter(path -> !path.isEmpty())
                .forEach(path -> {
                    if (isPattern(path)) {
                        patterns.add(path);
                    } else {
                        paths.add(path);
                    }
                });
        return new MockClientConfigView(true, project.getCode(), environment.getCode(),
                List.copyOf(paths), List.copyOf(patterns));
    }

    private static boolean isPattern(String path) {
        return path.indexOf('*') >= 0 || path.indexOf('{') >= 0 || path.indexOf('}') >= 0;
    }
}
