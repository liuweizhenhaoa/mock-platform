package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentAgentToken;
import com.example.mockplatform.dto.EnvironmentMockToken;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ProjectTokens;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.security.ProjectRole;
import com.example.mockplatform.service.ProjectService;
import com.example.mockplatform.service.StatsService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects")
public class ProjectController {

    private final ProjectService projectService;
    private final StatsService statsService;
    private final ProjectGuard projectGuard;
    private final AuthMode authMode;

    public ProjectController(ProjectService projectService, StatsService statsService,
                             ProjectGuard projectGuard, AuthMode authMode) {
        this.projectService = projectService;
        this.statsService = statsService;
        this.projectGuard = projectGuard;
        this.authMode = authMode;
    }

    @GetMapping
    public List<Project> list() {
        // Local mode is single-user and ADMIN is a cross-project platform role.
        if (authMode.isLocalMode() || CurrentUser.isAdmin()) {
            return projectService.list().stream().map(this::annotate).toList();
        }
        return projectService.listByOwnerOrMember(CurrentUser.username()).stream()
                .map(this::annotate)
                .toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Project create(@Valid @RequestBody ProjectRequest request) {
        return annotate(projectService.create(request, CurrentUser.username()));
    }

    @GetMapping("/{id}")
    public Project get(@PathVariable Long id) {
        return annotate(projectGuard.requireProject(id));
    }

    /**
     * Explicit reveal endpoint for full token values. Ownership is enforced by
     * ProjectGuard; lists and every other response only contain masked values.
     */
    @GetMapping("/{id}/tokens")
    public ProjectTokens tokens(@PathVariable Long id) {
        Project project = projectGuard.requireProjectOwner(id);
        return new ProjectTokens(project.getId(), project.getCode(),
                project.getAgentToken(), project.getMockToken(),
                !project.isAgentTokenDisabled(), project.isAgentTokenDeprecated(),
                project.getAgentTokenScope(), project.isMockTokenDeprecated(),
                project.getMockTokenScope());
    }

    /**
     * Reveals the token bound to one environment. The project-level token is deprecated, but the
     * environment token is the only credential accepted for non-default environments.
     */
    @GetMapping("/{id}/environments/{environmentId}/mock-token")
    public EnvironmentMockToken environmentMockToken(@PathVariable Long id,
                                                     @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        if (environment.getMockToken() == null || environment.getMockToken().isBlank()) {
            environment = projectService.rotateEnvironmentMockToken(environment);
        }
        return environmentToken(project, environment);
    }

    @PostMapping("/{id}/environments/{environmentId}/mock-token/rotate")
    public EnvironmentMockToken rotateEnvironmentMockToken(@PathVariable Long id,
                                                           @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        return environmentToken(project, projectService.rotateEnvironmentMockToken(environment));
    }

    /** Revocation is immediate; rotating the token is the way to re-enable access. */
    @PostMapping("/{id}/environments/{environmentId}/mock-token/revoke")
    public EnvironmentMockToken revokeEnvironmentMockToken(@PathVariable Long id,
                                                           @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        return environmentToken(project, projectService.revokeEnvironmentMockToken(environment));
    }

    private EnvironmentMockToken environmentToken(Project project, Environment environment) {
        return new EnvironmentMockToken(
                project.getId(),
                environment.getId(),
                environment.getCode(),
                environment.getName(),
                projectGuard.access().environmentOwner(project, environment),
                environment.isPersonal(),
                environment.isDefault(),
                environment.isMockTokenEnabled(),
                false,
                environment.getMockToken(),
                environment.getMockTokenMasked(),
                environment.getMockTokenUpdatedAt());
    }

    /**
     * Reveals the agent token bound to one environment. The project-level agent token is
     * deprecated; environment tokens are the only credential scoped to a single environment.
     */
    @GetMapping("/{id}/environments/{environmentId}/agent-token")
    public EnvironmentAgentToken environmentAgentToken(@PathVariable Long id,
                                                       @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        if (environment.getAgentToken() == null || environment.getAgentToken().isBlank()) {
            environment = projectService.rotateEnvironmentAgentToken(environment);
        }
        return environmentAgentToken(project, environment);
    }

    @PostMapping("/{id}/environments/{environmentId}/agent-token/rotate")
    public EnvironmentAgentToken rotateEnvironmentAgentToken(@PathVariable Long id,
                                                             @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        return environmentAgentToken(project, projectService.rotateEnvironmentAgentToken(environment));
    }

    /** Revocation is immediate; rotating the token is the way to re-enable agent access. */
    @PostMapping("/{id}/environments/{environmentId}/agent-token/revoke")
    public EnvironmentAgentToken revokeEnvironmentAgentToken(@PathVariable Long id,
                                                             @PathVariable Long environmentId) {
        Project project = projectGuard.requireProjectOwner(id);
        Environment environment = projectService.requireProjectEnvironment(id, environmentId);
        return environmentAgentToken(project, projectService.revokeEnvironmentAgentToken(environment));
    }

    private EnvironmentAgentToken environmentAgentToken(Project project, Environment environment) {
        return new EnvironmentAgentToken(
                project.getId(),
                environment.getId(),
                environment.getCode(),
                environment.getName(),
                projectGuard.access().environmentOwner(project, environment),
                environment.isPersonal(),
                environment.isDefault(),
                environment.isAgentTokenEnabled(),
                false,
                environment.getAgentToken(),
                environment.getAgentTokenMasked(),
                environment.getAgentTokenUpdatedAt());
    }

    @PutMapping("/{id}")
    public Project update(@PathVariable Long id, @Valid @RequestBody ProjectRequest request) {
        projectGuard.requireProjectOwner(id);
        return annotate(projectService.update(id, request));
    }

    /** Collaboration webhook; an empty url disables delivery. */
    @PutMapping("/{id}/webhook")
    public Project updateWebhook(@PathVariable Long id, @RequestBody Map<String, String> body) {
        projectGuard.requireProjectOwner(id);
        return annotate(projectService.updateWebhook(id, body == null ? null : body.get("url")));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        projectGuard.requireProjectOwner(id);
        projectService.delete(id);
    }

    @GetMapping("/{id}/environments")
    public List<Environment> environments(@PathVariable Long id) {
        Project project = projectGuard.requireProject(id);
        ensurePersonalEnvironmentForMember(project);
        return projectGuard.listAccessibleEnvironments(id).stream()
                .map(this::annotateEnvironment)
                .toList();
    }

    /**
     * Idempotently creates the caller's personal {@code dev-{user}} environment. Visible to the
     * owner of the environment and the project owner only; it is never exported or grantable.
     */
    @PostMapping("/{id}/environments/personal")
    public Environment personalEnvironment(@PathVariable Long id) {
        Project project = projectGuard.requireProject(id);
        if (authMode.isLocalMode()) {
            throw new IllegalStateException("本机免登录模式下没有个人环境");
        }
        return annotateEnvironment(projectService.ensurePersonalEnvironment(project, CurrentUser.username()));
    }

    @PostMapping("/{id}/environments")
    @ResponseStatus(HttpStatus.CREATED)
    public Environment createEnvironment(@PathVariable Long id,
                                         @Valid @RequestBody EnvironmentRequest request) {
        projectGuard.requireProjectOwner(id);
        return annotateEnvironment(projectService.createEnvironment(id, request));
    }

    @PostMapping("/{id}/agent-token/rotate")
    public Project rotateAgentToken(@PathVariable Long id) {
        projectGuard.requireProjectOwner(id);
        return projectService.rotateAgentToken(id);
    }

    @PostMapping("/{id}/agent-token/disable")
    public Project disableAgentToken(@PathVariable Long id) {
        projectGuard.requireProjectOwner(id);
        return projectService.disableAgentToken(id);
    }

    @PostMapping("/{id}/agent-token/enable")
    public Project enableAgentToken(@PathVariable Long id) {
        projectGuard.requireProjectOwner(id);
        return projectService.enableAgentToken(id);
    }

    @GetMapping("/{id}/stats")
    public Map<String, Object> stats(@PathVariable Long id,
                                     @RequestParam(required = false) String environment) {
        projectGuard.requireProject(id);
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(id, environment);
            return statsService.stats(id, environment);
        }
        if (!projectGuard.hasFullEnvironmentAccess(id)) {
            return statsService.statsScoped(id, projectGuard.listAccessibleEnvironments(id));
        }
        return statsService.stats(id, null);
    }

    private void ensurePersonalEnvironmentForMember(Project project) {
        if (authMode.isLocalMode()) {
            return;
        }
        // Owners/ADMIN keep their existing environment list unchanged; only non-owner members get
        // a lazily created personal workspace. Creation stays explicit for owners.
        ProjectRole role = projectGuard.access().roleOnProject(project);
        if (role == ProjectRole.EDITOR || role == ProjectRole.VIEWER) {
            projectService.ensurePersonalEnvironment(project, CurrentUser.username());
        }
    }

    private Environment annotateEnvironment(Environment environment) {
        Project project = projectGuard.requireProject(environment.getProjectId());
        environment.setAccess(projectGuard.access().accessOn(project, environment).label());
        return environment;
    }

    private Project annotate(Project project) {
        project.setAccess(projectGuard.access().roleOnProject(project).label());
        return project;
    }
}
