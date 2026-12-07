package com.example.mockplatform.controller;

import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.LogService;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/projects/{projectId}/logs")
public class LogController {

    private final LogService logService;
    private final ProjectGuard projectGuard;

    public LogController(LogService logService, ProjectGuard projectGuard) {
        this.logService = logService;
        this.projectGuard = projectGuard;
    }

    @GetMapping
    public Page<InvocationLog> list(@PathVariable Long projectId,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(required = false) Boolean matched,
                                    @RequestParam(required = false) String environment,
                                    @RequestParam(required = false) String traceId,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        projectGuard.requireProject(projectId);
        return logService.query(projectId, type, matched, environment, traceId, page, size);
    }

    @GetMapping("/{logId}")
    public InvocationLog detail(@PathVariable Long projectId, @PathVariable Long logId) {
        projectGuard.requireProject(projectId);
        return logService.get(projectId, logId);
    }
}
