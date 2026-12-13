package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.PostmanExportService;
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

@RestController
@RequestMapping("/api")
public class PostmanExportController {

    private final PostmanExportService exportService;
    private final ProjectGuard projectGuard;

    public PostmanExportController(PostmanExportService exportService, ProjectGuard projectGuard) {
        this.exportService = exportService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/http-rules/export/postman")
    public ResponseEntity<byte[]> export(@PathVariable Long projectId,
                                         @RequestParam(required = false) String environment) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        PostmanExportService.Result result = exportService.export(projectId, environment);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename(result.fileName(), StandardCharsets.UTF_8).build());
        headers.set("X-Mock-Warnings-Count", String.valueOf(result.warnings().size()));
        if (!result.warnings().isEmpty()) {
            headers.set("X-Mock-Export-Warnings", URLEncoder.encode(
                    String.join("\n", result.warnings()), StandardCharsets.UTF_8));
        }
        return new ResponseEntity<>(result.content(), headers, HttpStatus.OK);
    }
}
