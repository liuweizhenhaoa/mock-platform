package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ProjectService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/environments")
public class EnvironmentController {

    private final ProjectService projectService;
    private final ProjectGuard projectGuard;

    public EnvironmentController(ProjectService projectService, ProjectGuard projectGuard) {
        this.projectService = projectService;
        this.projectGuard = projectGuard;
    }

    @DeleteMapping("/{environmentId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long environmentId) {
        projectGuard.requireEnvironment(environmentId);
        projectService.deleteEnvironment(environmentId);
    }
}
