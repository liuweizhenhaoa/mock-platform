package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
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

    public ProjectController(ProjectService projectService, StatsService statsService) {
        this.projectService = projectService;
        this.statsService = statsService;
    }

    @GetMapping
    public List<Project> list() {
        return projectService.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public Project create(@Valid @RequestBody ProjectRequest request) {
        return projectService.create(request);
    }

    @GetMapping("/{id}")
    public Project get(@PathVariable Long id) {
        return projectService.get(id);
    }

    @PutMapping("/{id}")
    public Project update(@PathVariable Long id, @Valid @RequestBody ProjectRequest request) {
        return projectService.update(id, request);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long id) {
        projectService.delete(id);
    }

    @GetMapping("/{id}/environments")
    public List<Environment> environments(@PathVariable Long id) {
        return projectService.listEnvironments(id);
    }

    @PostMapping("/{id}/environments")
    @ResponseStatus(HttpStatus.CREATED)
    public Environment createEnvironment(@PathVariable Long id,
                                         @Valid @RequestBody EnvironmentRequest request) {
        return projectService.createEnvironment(id, request);
    }

    @GetMapping("/{id}/stats")
    public Map<String, Object> stats(@PathVariable Long id) {
        return statsService.stats(id);
    }
}
