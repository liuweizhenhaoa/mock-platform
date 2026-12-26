package com.example.mockplatform.controller;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ScenarioService;
import com.example.mockplatform.service.ScenarioService.Activation;
import com.example.mockplatform.service.ScenarioService.Batch;
import com.example.mockplatform.service.ScenarioService.Definition;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/projects/{projectId}/scenarios")
public class ScenarioController {

    private final ProjectGuard projectGuard;
    private final ScenarioService service;

    public ScenarioController(ProjectGuard projectGuard, ScenarioService service) {
        this.projectGuard = projectGuard;
        this.service = service;
    }

    private Environment scope(Long projectId, String environment) {
        return projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
    }

    @GetMapping
    public List<Definition> list(@PathVariable Long projectId,
                                 @RequestParam String environment) {
        return service.list(scope(projectId, environment));
    }

    @PostMapping
    public List<String> create(@PathVariable Long projectId,
                               @RequestParam String environment,
                               @Valid @RequestBody Batch batch) {
        return service.save(scope(projectId, environment), batch, false);
    }

    @PutMapping
    public List<String> update(@PathVariable Long projectId,
                               @RequestParam String environment,
                               @Valid @RequestBody Batch batch) {
        return service.save(scope(projectId, environment), batch, true);
    }

    @GetMapping("/session")
    public Map<String, Object> current(@PathVariable Long projectId,
                                       @RequestParam String environment,
                                       @RequestParam String slot) {
        return service.current(scope(projectId, environment), slot);
    }

    @PostMapping("/session")
    public Map<String, Object> use(@PathVariable Long projectId,
                                   @RequestParam String environment,
                                   @RequestParam String slot, @Valid @RequestBody Activation request) {
        return service.activate(scope(projectId, environment), slot, request);
    }

    @PostMapping("/off")
    public Map<String, Boolean> off(@PathVariable Long projectId,
                                    @RequestParam String environment,
                                    @RequestParam String slot) {
        service.off(scope(projectId, environment), slot);
        return Map.of("active", false);
    }
}
