package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.OpenApiExportService;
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
import org.springframework.web.server.ResponseStatusException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Read-only export endpoint. Export never mutates rules and is therefore allowed in
 * production environments just like the JSON export of a single rule.
 */
@RestController
@RequestMapping("/api")
public class OpenApiExportController {

    private final OpenApiExportService exportService;
    private final ProjectGuard projectGuard;

    public OpenApiExportController(OpenApiExportService exportService, ProjectGuard projectGuard) {
        this.exportService = exportService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/http-rules/export/openapi")
    public ResponseEntity<byte[]> export(@PathVariable Long projectId,
                                         @RequestParam(required = false) String environment) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        OpenApiExportService.Result result = exportService.export(projectId, environment);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(result.fileName(), StandardCharsets.UTF_8).build());
        headers.set("X-Mock-Warnings-Count", String.valueOf(result.warnings().size()));
        if (!result.warnings().isEmpty()) {
            // URL-encoded because warning text is Chinese and HTTP headers are ISO-8859-1.
            headers.set("X-Mock-Export-Warnings", URLEncoder.encode(
                    String.join("\n", result.warnings()), StandardCharsets.UTF_8));
        }
        return new ResponseEntity<>(result.content(), headers, HttpStatus.OK);
    }
}
