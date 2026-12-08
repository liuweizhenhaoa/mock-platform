package com.example.mockplatform.controller;

import com.example.mockplatform.common.NotFoundException;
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
        if (environment != null && !environment.isBlank()) {
            // Historical filters must keep accepting unknown codes: ENV_NOT_FOUND diagnostics are
            // stored under the requested code. Existing private environments stay hidden.
            projectGuard.requireExistingEnvironmentCodeForRead(projectId, environment);
            return logService.query(projectId, type, matched, environment, traceId, page, size);
        }
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            return logService.queryScoped(projectId, type, matched,
                    projectGuard.accessibleEnvironmentCodes(projectId), traceId, page, size);
        }
        return logService.query(projectId, type, matched, null, traceId, page, size);
    }

    @GetMapping("/{logId}")
    public InvocationLog detail(@PathVariable Long projectId, @PathVariable Long logId) {
        projectGuard.requireProject(projectId);
        InvocationLog entry = logService.get(projectId, logId);
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            boolean visible = entry.getEnvironment() != null
                    && projectGuard.accessibleEnvironmentCodes(projectId).contains(entry.getEnvironment());
            if (!visible) {
                throw new NotFoundException("Invocation log " + logId + " not found");
            }
        }
        return entry;
    }
}
