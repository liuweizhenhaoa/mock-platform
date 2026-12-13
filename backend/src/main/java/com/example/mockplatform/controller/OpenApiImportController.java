package com.example.mockplatform.controller;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.OpenApiImportPreview;
import com.example.mockplatform.dto.OpenApiImportResult;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.OpenApiImportService;
import com.example.mockplatform.service.OpenApiSpecParser;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * Import HTTP mock rules from an OpenAPI 3.x / Swagger 2 document.
 *
 * <p>Both endpoints require EDIT on the target environment (not merely ADMIN), the environment
 * must belong to the project, and production environments stay blocked by {@link
 * com.example.mockplatform.service.ProductionGuard}. The upload limit mirrors the existing
 * project import (20MB).</p>
 */
@RestController
@RequestMapping("/api")
public class OpenApiImportController {

    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private final OpenApiImportService importService;
    private final ProjectGuard projectGuard;

    public OpenApiImportController(OpenApiImportService importService, ProjectGuard projectGuard) {
        this.importService = importService;
        this.projectGuard = projectGuard;
    }

    @PostMapping(value = "/projects/{projectId}/http-rules/import/openapi/preview",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OpenApiImportPreview preview(
            @PathVariable Long projectId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("environmentId") Long environmentId,
            @RequestParam(defaultValue = "false") boolean onlyWithExample,
            @RequestParam(defaultValue = "false") boolean includeMatchConditions,
            @RequestParam(defaultValue = "false") boolean stripBasePath,
            @RequestParam(required = false) String expiresAt) {
        Environment environment = projectGuard.requireRequestedEnvironment(
                projectId, environmentId, AccessLevel.EDIT);
        byte[] bytes = read(file);
        return importService.preview(environment, bytes,
                new OpenApiSpecParser.Options(onlyWithExample, includeMatchConditions, stripBasePath),
                parseExpiry(expiresAt));
    }

    @PostMapping(value = "/projects/{projectId}/http-rules/import/openapi/execute",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public OpenApiImportResult execute(
            @PathVariable Long projectId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("environmentId") Long environmentId,
            @RequestParam(defaultValue = "skip") String conflictStrategy,
            @RequestParam(name = "include", required = false) List<String> include,
            @RequestParam("specHash") String specHash,
            @RequestParam(defaultValue = "false") boolean onlyWithExample,
            @RequestParam(defaultValue = "false") boolean includeMatchConditions,
            @RequestParam(defaultValue = "false") boolean stripBasePath,
            @RequestParam(required = false) String expiresAt) {
        Environment environment = projectGuard.requireRequestedEnvironment(
                projectId, environmentId, AccessLevel.EDIT);
        byte[] bytes = read(file);
        return importService.execute(projectId, environment, bytes, specHash,
                new OpenApiSpecParser.Options(onlyWithExample, includeMatchConditions, stripBasePath),
                parseExpiry(expiresAt), conflictStrategy, include,
                file.getOriginalFilename());
    }

    private byte[] read(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ImportException.validation("请选择要导入的 OpenAPI/Swagger 文件",
                    List.of(new ImportError("file", null, "file", "文件不能为空")));
        }
        if (file.getSize() > MAX_FILE_BYTES) {
            throw ImportException.tooLarge(file.getSize());
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw ImportException.validation("读取文件失败",
                    List.of(new ImportError("file", null, "file", "读取文件失败：" + e.getMessage())));
        }
    }

    /** Absent/blank keeps the default: a permanent rule (no expiry). */
    private Instant parseExpiry(String expiresAt) {
        if (expiresAt == null || expiresAt.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(expiresAt.trim());
        } catch (DateTimeParseException e) {
            throw ImportException.validation("expiresAt 不是合法的 ISO-8601 时间",
                    List.of(new ImportError("expiresAt", null, "expiresAt",
                            "示例：2026-12-31T23:59:59Z")));
        }
    }
}
