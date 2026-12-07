package com.example.mockplatform.controller;

import com.example.mockplatform.dto.RuleTemplateRequest;
import com.example.mockplatform.entity.RuleTemplate;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.RuleTemplateService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Project-scoped reusable rule templates. Every route checks the project explicitly; template
 * ids are resolved within that project only.
 */
@RestController
@RequestMapping("/api/projects/{projectId}/rule-templates")
public class RuleTemplateController {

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
        projectGuard.requireProject(projectId);
        return templateService.create(projectId, request);
    }

    @DeleteMapping("/{templateId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable Long projectId, @PathVariable Long templateId) {
        projectGuard.requireProject(projectId);
        templateService.delete(projectId, templateId);
    }
}
