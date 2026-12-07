package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ProjectService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/environments")
public class EnvironmentController {

    private final ProjectService projectService;
    private final ProjectGuard projectGuard;

    public EnvironmentController(ProjectService projectService, ProjectGuard projectGuard) {
        this.projectService = projectService;
        this.projectGuard = projectGuard;
    }

    /**
     * Renames an environment or edits its description. The code is immutable.
     */
    @PutMapping("/{environmentId}")
    public Environment update(@PathVariable Long environmentId,
                              @Valid @RequestBody EnvironmentUpdateRequest request) {
        projectGuard.requireEnvironment(environmentId);
        return projectService.updateEnvironment(environmentId, request);
    }

    @PostMapping("/{environmentId}/default")
    public Environment setDefault(@PathVariable Long environmentId) {
        projectGuard.requireEnvironment(environmentId);
        return projectService.setDefaultEnvironment(environmentId);
    }

    @DeleteMapping("/{environmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long environmentId) {
        projectGuard.requireEnvironment(environmentId);
        projectService.deleteEnvironment(environmentId);
    }
}
