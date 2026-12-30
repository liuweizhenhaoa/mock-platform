package com.example.mockplatform.controller;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.OpenApiContractSyncService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * One-click contract sync between an uploaded OpenAPI document and one environment's rules.
 *
 * <p>Unlike the read-only coverage endpoint this writes, so it requires EDIT on the environment
 * and production environments are rejected outright. Missing rules are created, drifted
 * same-owner rules are only overwritten when {@code updateChanged} is set, and document-extra
 * rules are only disabled (never deleted) when {@code disableExtra} is set. The upload limit
 * mirrors the coverage/import endpoints (20MB).</p>
 */
@RestController
@RequestMapping("/api")
public class OpenApiContractSyncController {

    private static final long MAX_FILE_BYTES = 20L * 1024 * 1024;

    private final OpenApiContractSyncService syncService;
    private final ProjectGuard projectGuard;

    public OpenApiContractSyncController(OpenApiContractSyncService syncService,
                                         ProjectGuard projectGuard) {
        this.syncService = syncService;
        this.projectGuard = projectGuard;
    }

    @PostMapping(value = "/projects/{projectId}/http-rules/contract/sync",
            consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> sync(
            @PathVariable Long projectId,
            @RequestParam("file") MultipartFile file,
            @RequestParam("environmentId") Long environmentId,
            @RequestParam(defaultValue = "true") boolean createMissing,
            @RequestParam(defaultValue = "false") boolean updateChanged,
            @RequestParam(defaultValue = "false") boolean disableExtra) {
        Environment environment = projectGuard.requireRequestedEnvironment(
                projectId, environmentId, AccessLevel.EDIT);
        byte[] bytes = read(file);
        return syncService.sync(environment, bytes, createMissing, updateChanged, disableExtra,
                file.getOriginalFilename());
    }

    private byte[] read(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ImportException.validation("请选择 OpenAPI/Swagger 文件",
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
}
