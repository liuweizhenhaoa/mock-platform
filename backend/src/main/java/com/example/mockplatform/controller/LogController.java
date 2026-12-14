package com.example.mockplatform.controller;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.LogCsvWriter;
import com.example.mockplatform.service.LogService;
import org.springframework.data.domain.Page;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@RestController
@RequestMapping("/api/projects/{projectId}/logs")
public class LogController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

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
                                    @RequestParam(required = false) String instanceId,
                                    @RequestParam(required = false) String traceId,
                                    @RequestParam(required = false) String tradeBatch,
                                    @RequestParam(required = false) String headerName,
                                    @RequestParam(required = false) String headerValue,
                                    @RequestParam(required = false) Long ruleId,
                                    @RequestParam(required = false) String path,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        if (environment != null && !environment.isBlank()) {
            // Historical filters must keep accepting unknown codes: ENV_NOT_FOUND diagnostics are
            // stored under the requested code. Existing private environments stay hidden.
            projectGuard.requireExistingEnvironmentCodeForRead(projectId, environment);
            return logService.query(projectId, type, matched, environment, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, page, size);
        }
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            return logService.queryScoped(projectId, type, matched,
                    projectGuard.accessibleEnvironmentCodes(projectId), instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue, page, size);
        }
        return logService.query(projectId, type, matched, null, instanceId, traceId,
                ruleId, path, tradeBatch, headerName, headerValue, page, size);
    }

    @GetMapping("/export")
    public ResponseEntity<byte[]> export(@PathVariable Long projectId,
                                         @RequestParam(required = false) String type,
                                         @RequestParam(required = false) Boolean matched,
                                         @RequestParam(required = false) String environment,
                                         @RequestParam(required = false) String instanceId,
                                         @RequestParam(required = false) String traceId,
                                         @RequestParam(required = false) String tradeBatch,
                                         @RequestParam(required = false) String headerName,
                                         @RequestParam(required = false) String headerValue,
                                         @RequestParam(required = false) Long ruleId,
                                         @RequestParam(required = false) String path) {
        LogService.LogExport export;
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireExistingEnvironmentCodeForRead(projectId, environment);
            export = logService.export(projectId, type, matched, environment, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue);
        } else if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            export = logService.exportScoped(projectId, type, matched,
                    projectGuard.accessibleEnvironmentCodes(projectId), instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue);
        } else {
            export = logService.export(projectId, type, matched, null, instanceId, traceId,
                    ruleId, path, tradeBatch, headerName, headerValue);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("invocation-logs-" + projectId + "-"
                        + LocalDateTime.now().format(FILE_TIME) + ".csv", StandardCharsets.UTF_8)
                .build());
        headers.set("X-Export-Count", String.valueOf(export.rows().size()));
        headers.set("X-Export-Truncated", String.valueOf(export.truncated()));
        return new ResponseEntity<>(LogCsvWriter.write(export.rows()), headers, HttpStatus.OK);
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
