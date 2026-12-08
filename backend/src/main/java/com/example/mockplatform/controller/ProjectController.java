package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ProjectTokens;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.security.ProjectGuard;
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
        Project project = projectGuard.requireProject(id);
        return new ProjectTokens(project.getId(), project.getCode(),
                project.getAgentToken(), project.getMockToken(),
                !project.isAgentTokenDisabled());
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
        projectGuard.requireProject(id);
        return projectService.listEnvironments(id);
    }

    @PostMapping("/{id}/environments")
    @ResponseStatus(HttpStatus.CREATED)
    public Environment createEnvironment(@PathVariable Long id,
                                         @Valid @RequestBody EnvironmentRequest request) {
        projectGuard.requireProject(id);
        return projectService.createEnvironment(id, request);
    }

    @PostMapping("/{id}/agent-token/rotate")
    public Project rotateAgentToken(@PathVariable Long id) {
        projectGuard.requireProject(id);
        return projectService.rotateAgentToken(id);
    }

    @PostMapping("/{id}/agent-token/disable")
    public Project disableAgentToken(@PathVariable Long id) {
        projectGuard.requireProject(id);
        return projectService.disableAgentToken(id);
    }

    @PostMapping("/{id}/agent-token/enable")
    public Project enableAgentToken(@PathVariable Long id) {
        projectGuard.requireProject(id);
        return projectService.enableAgentToken(id);
    }

    @GetMapping("/{id}/stats")
    public Map<String, Object> stats(@PathVariable Long id,
                                     @RequestParam(required = false) String environment) {
        projectGuard.requireProject(id);
        return statsService.stats(id, environment);
    }

    private Project annotate(Project project) {
        project.setAccess(projectGuard.access().roleOnProject(project).label());
        return project;
    }
}
