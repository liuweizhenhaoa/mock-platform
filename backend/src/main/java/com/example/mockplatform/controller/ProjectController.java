package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.ProjectCloneRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.security.ProjectRole;
import com.example.mockplatform.service.SampleProjectService;
import com.example.mockplatform.service.PortabilityService;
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
    private final PortabilityService portabilityService;
    private final SampleProjectService sampleProjectService;

    public ProjectController(ProjectService projectService, StatsService statsService,
                             ProjectGuard projectGuard, AuthMode authMode,
                             PortabilityService portabilityService,
                             SampleProjectService sampleProjectService) {
        this.projectService = projectService;
        this.statsService = statsService;
        this.projectGuard = projectGuard;
        this.authMode = authMode;
        this.portabilityService = portabilityService;
        this.sampleProjectService = sampleProjectService;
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

    /**
     * 示例项目（R34）：一键创建带 9 条规则 + 1 个场景的演示项目，返回项目、环境、规则清单与上手步骤。
     */
    @PostMapping("/sample")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> createSample() {
        return sampleProjectService.createSample(CurrentUser.username());
    }

    @GetMapping("/{id}")
    public Project get(@PathVariable Long id) {
        return annotate(projectGuard.requireProject(id));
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

    /**
     * Deep-copies the project (environments + HTTP/method/MQ rules). Rules are created disabled;
     * the caller must be the project owner.
     */
    @PostMapping("/{id}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public ImportResult clone(@PathVariable Long id,
                              @Valid @RequestBody(required = false) ProjectCloneRequest request) {
        projectGuard.requireProjectOwner(id);
        return portabilityService.cloneProject(id, request);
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
