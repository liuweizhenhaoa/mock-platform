package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentCloneRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.EnvironmentCloneService;
import com.example.mockplatform.service.ProjectService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/environments")
public class EnvironmentController {

    private final ProjectService projectService;
    private final ProjectGuard projectGuard;
    private final EnvironmentCloneService cloneService;

    public EnvironmentController(ProjectService projectService, ProjectGuard projectGuard,
                                 EnvironmentCloneService cloneService) {
        this.projectService = projectService;
        this.projectGuard = projectGuard;
        this.cloneService = cloneService;
    }

    /**
     * Renames an environment or edits its description. The code is immutable.
     */
    @PutMapping("/{environmentId}")
    public Environment update(@PathVariable Long environmentId,
                              @Valid @RequestBody EnvironmentUpdateRequest request) {
        projectGuard.requireEnvironmentManage(environmentId);
        return annotate(projectService.updateEnvironment(environmentId, request));
    }

    @PostMapping("/{environmentId}/default")
    public Environment setDefault(@PathVariable Long environmentId) {
        Environment environment = projectGuard.requireEnvironmentManage(environmentId);
        projectGuard.requireProjectOwner(environment.getProjectId());
        return annotate(projectService.setDefaultEnvironment(environmentId));
    }

    /** Copies an environment and, by default, its HTTP rules; credentials are not copied. */
    @PostMapping("/{environmentId}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public Environment clone(@PathVariable Long environmentId,
                             @Valid @RequestBody(required = false) EnvironmentCloneRequest request) {
        Environment source = projectGuard.requireEnvironmentManage(environmentId);
        return annotate(cloneService.clone(source, request));
    }

    @DeleteMapping("/{environmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long environmentId) {
        projectGuard.requireEnvironmentManage(environmentId);
        projectService.deleteEnvironment(environmentId);
    }

    private Environment annotate(Environment environment) {
        Project project = projectGuard.requireProject(environment.getProjectId());
        environment.setAccess(projectGuard.access().accessOn(project, environment).label());
        return environment;
    }
}
