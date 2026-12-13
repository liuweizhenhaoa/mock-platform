package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleDiagnosticsService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class HttpRuleDiagnosticsController {

    private final HttpRuleDiagnosticsService diagnosticsService;
    private final ProjectGuard projectGuard;

    public HttpRuleDiagnosticsController(HttpRuleDiagnosticsService diagnosticsService,
                                         ProjectGuard projectGuard) {
        this.diagnosticsService = diagnosticsService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/http-rules/diagnostics")
    public Map<String, Object> diagnostics(@PathVariable Long projectId,
                                           @RequestParam(required = false) String environment) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return diagnosticsService.diagnose(projectId, environment);
    }
}
