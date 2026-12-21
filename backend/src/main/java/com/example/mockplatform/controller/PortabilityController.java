package com.example.mockplatform.controller;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.ImportPreview;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.PortabilityService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Admin-only project configuration transfer. Export never includes credentials; import accepts a
 * single JSON file (schemaVersion 1-2) up to 20MB and validates the whole file before writing.
 */
@RestController
@RequestMapping("/api")
public class PortabilityController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final PortabilityService portabilityService;
    private final ProjectGuard projectGuard;

    public PortabilityController(PortabilityService portabilityService, ProjectGuard projectGuard) {
        this.portabilityService = portabilityService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{id}/export")
    public ResponseEntity<ExportBundle> export(@PathVariable Long id) {
        CurrentUser.requireAdmin();
        projectGuard.requireProject(id);
        ExportBundle bundle = portabilityService.export(id);
        // "mock-project-…": an importable project bundle, deliberately not named like the SDK's
        // mock.config.json, which is a frontend bootstrap file and cannot be imported.
        String filename = "mock-project-" + bundle.project().code() + "-"
                + LocalDateTime.now().format(FILE_TIME) + ".json";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(bundle);
    }

    @PostMapping(value = "/import/dry-run", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportPreview dryRun(@RequestParam("file") MultipartFile file) {
        CurrentUser.requireAdmin();
        return portabilityService.dryRun(read(file));
    }

    @PostMapping(value = "/import/execute", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ImportResult execute(@RequestParam("file") MultipartFile file,
                                @RequestParam(value = "mode", required = false) String mode) {
        CurrentUser.requireAdmin();
        return portabilityService.execute(read(file), mode);
    }

    private byte[] read(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ImportException.validation("Import file is required",
                    List.of(new ImportError("file", null, "file", "请选择要导入的 JSON 文件")));
        }
        if (file.getSize() > PortabilityService.MAX_FILE_BYTES) {
            throw ImportException.tooLarge(file.getSize());
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw ImportException.validation("Unable to read import file",
                    List.of(new ImportError("file", null, "file", "读取文件失败：" + e.getMessage())));
        }
    }
}
