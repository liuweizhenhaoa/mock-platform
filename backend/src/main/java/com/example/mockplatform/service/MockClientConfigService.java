package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.MockClientConfigView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import lombok.extern.slf4j.Slf4j;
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
@Slf4j
@Service
public class MockClientConfigService {

    /**
     * The single outward wording for "this projectCode/envCode pair is not mocked". Shared by the
     * unknown-project and unknown-environment branches on purpose so the answer cannot be used to
     * tell them apart. See {@code docs/mock-client-errors.md} (错误码索引) for the troubleshooting path.
     */
    public static final String UNKNOWN_TARGET_MESSAGE =
            "项目或环境不存在：请核对 projectCode 与 envCode（两者任一不存在都是这个答案）";

    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;

    public MockClientConfigService(ProjectRepository projectRepository,
                                   ProjectService projectService,
                                   EnvironmentRepository environmentRepository,
                                   HttpMockRuleRepository ruleRepository) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
    }

    @Transactional(readOnly = true)
    public MockClientConfigView config(String projectCode, String envCode) {
        if (projectCode == null || projectCode.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Missing project code");
        }
        // An unknown project or environment answers the same 200 / enabled=false shape as a stopped
        // one. This endpoint can be read without a session, so a distinct 404 would make it a
        // project-code enumerator; the developer still gets the reason in `message`.
        //
        // Both branches share ONE wording on purpose. "project missing" and "environment missing"
        // previously read differently, which (a) let a caller confirm a projectCode exists simply by
        // guessing envCodes, and (b) made people file two names for the same onboarding symptom.
        // The echoed projectCode/envCode plus the logs tell the platform operator which half failed.
        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            log.info("mock-client config: unknown projectCode requested");
            return unavailable(projectCode, envCode, UNKNOWN_TARGET_MESSAGE);
        }
        Environment environment;
        try {
            environment = resolveEnvironment(project, envCode);
        } catch (NotFoundException ex) {
            log.info("mock-client config: unknown environmentCode requested for a known project");
            return unavailable(project.getCode(), envCode, UNKNOWN_TARGET_MESSAGE);
        }
        if (environment.isProduction()) {
            // Production must never hand out mock paths, even if legacy rules still exist there.
            return unavailable(project.getCode(), environment.getCode(),
                    "该环境标记为生产环境，平台不会下发 mock 路径");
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
                List.copyOf(paths), List.copyOf(patterns), null);
    }

    private MockClientConfigView unavailable(String projectCode, String envCode, String message) {
        return new MockClientConfigView(false, projectCode, envCode, List.of(), List.of(), message);
    }

    private Environment resolveEnvironment(Project project, String envCode) {
        String code = envCode == null ? null : envCode.trim();
        if (code == null || code.isEmpty()) {
            return projectService.resolveEnvironment(project.getId(), null);
        }
        return environmentRepository.findByProjectIdAndCode(project.getId(), code)
                .orElseThrow(() -> new NotFoundException(
                        "Environment code '" + code + "' not found in project " + project.getCode()));
    }

    private static boolean isPattern(String path) {
        return path.indexOf('*') >= 0 || path.indexOf('{') >= 0 || path.indexOf('}') >= 0;
    }
}
