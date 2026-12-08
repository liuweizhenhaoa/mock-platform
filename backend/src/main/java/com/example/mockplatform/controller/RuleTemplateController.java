package com.example.mockplatform.controller;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.RuleTemplateBundle;
import com.example.mockplatform.dto.RuleTemplateImportPreview;
import com.example.mockplatform.dto.RuleTemplateImportResult;
import com.example.mockplatform.dto.RuleTemplateRequest;
import com.example.mockplatform.entity.RuleTemplate;
import com.example.mockplatform.entity.RuleTemplateVersion;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.PortabilityService;
import com.example.mockplatform.service.RuleTemplateService;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Project-scoped reusable rule templates. Every route checks the project explicitly; template
 * ids are resolved within that project only. Template pack export/import mirrors project config
 * transfer: admin-only, dry-run first, merge/copy on execute, invalid packs never written.
 */
@RestController
@RequestMapping("/api/projects/{projectId}/rule-templates")
public class RuleTemplateController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final RuleTemplateService templateService;
    private final ProjectGuard projectGuard;

    public RuleTemplateController(RuleTemplateService templateService, ProjectGuard projectGuard) {
        this.templateService = templateService;
        this.projectGuard = projectGuard;
    }

    @GetMapping
    public List<RuleTemplate> list(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        return templateService.list(projectId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public RuleTemplate create(@PathVariable Long projectId,
                               @Valid @RequestBody RuleTemplateRequest request) {
        projectGuard.requireProjectEditor(projectId);
        return templateService.create(projectId, request);
    }

    @PutMapping("/{templateId}")
    public RuleTemplate update(@PathVariable Long projectId, @PathVariable Long templateId,
                               @Valid @RequestBody RuleTemplateRequest request) {
        projectGuard.requireProjectEditor(projectId);
        return templateService.update(projectId, templateId, request);
    }

    @GetMapping("/{templateId}/versions")
    public List<RuleTemplateVersion> versions(@PathVariable Long projectId,
                                              @PathVariable Long templateId) {
        projectGuard.requireProject(projectId);
        return templateService.versions(projectId, templateId);
    }

    @DeleteMapping("/{templateId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long projectId, @PathVariable Long templateId) {
        projectGuard.requireProjectEditor(projectId);
        templateService.delete(projectId, templateId);
    }

    @GetMapping("/export")
    public ResponseEntity<RuleTemplateBundle> export(@PathVariable Long projectId) {
        CurrentUser.requireAdmin();
        projectGuard.requireProject(projectId);
        RuleTemplateBundle bundle = templateService.export(projectId);
        String filename = "mock-templates-" + bundle.projectCode() + "-"
                + LocalDateTime.now().format(FILE_TIME) + ".json";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(bundle);
    }

    @PostMapping(value = "/import/dry-run", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public RuleTemplateImportPreview dryRun(@PathVariable Long projectId,
                                            @RequestParam("file") MultipartFile file) {
        CurrentUser.requireAdmin();
        projectGuard.requireProject(projectId);
        return templateService.dryRun(projectId, read(file));
    }

    @PostMapping(value = "/import/execute", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public RuleTemplateImportResult execute(@PathVariable Long projectId,
                                            @RequestParam("file") MultipartFile file,
                                            @RequestParam(value = "mode", required = false) String mode) {
        CurrentUser.requireAdmin();
        projectGuard.requireProject(projectId);
        return templateService.execute(projectId, read(file), mode);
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
