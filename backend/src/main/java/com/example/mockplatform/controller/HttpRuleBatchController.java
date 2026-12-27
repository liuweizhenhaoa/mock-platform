package com.example.mockplatform.controller;

import com.example.mockplatform.dto.BatchConditionsRequest;
import com.example.mockplatform.dto.BatchCreateRequest;
import com.example.mockplatform.dto.BatchCreateResult;
import com.example.mockplatform.dto.BatchResponseRequest;
import com.example.mockplatform.dto.BatchRulePreviewRequest;
import com.example.mockplatform.dto.BatchRulePreviewResponse;
import com.example.mockplatform.dto.BatchUndoPreviewResponse;
import com.example.mockplatform.dto.BatchUndoRequest;
import com.example.mockplatform.dto.BatchUndoResult;
import com.example.mockplatform.dto.BatchUpdateResult;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleBatchService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.Objects;

/**
 * Batch Mock wizard endpoints. Every route requires EDIT access on the target environment;
 * production environments are rejected inside the service for preview, create and updates.
 */
@RestController
@RequestMapping("/api/projects/{projectId}/http-rules/batch")
public class HttpRuleBatchController {

    private final HttpRuleBatchService batchService;
    private final ProjectGuard projectGuard;

    public HttpRuleBatchController(HttpRuleBatchService batchService, ProjectGuard projectGuard) {
        this.batchService = batchService;
        this.projectGuard = projectGuard;
    }

    @PostMapping("/preview")
    public BatchRulePreviewResponse preview(@PathVariable Long projectId,
                                            @RequestBody BatchRulePreviewRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量预检请求体不能为空");
        }
        projectGuard.requireRequestedEnvironment(projectId, request.environmentId(), AccessLevel.EDIT);
        return batchService.preview(projectId, request);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public BatchCreateResult create(@PathVariable Long projectId,
                                    @RequestBody BatchCreateRequest request,
                                    @RequestParam(defaultValue = "false") boolean force,
                                    @RequestParam(required = false) String idempotencyKey,
                                    @RequestHeader(value = "Idempotency-Key", required = false)
                                    String headerIdempotencyKey) {
        if (request == null || request.rules() == null || request.rules().isEmpty()) {
            throw new IllegalArgumentException("批量创建至少需要 1 条规则");
        }
        for (HttpRuleRequest rule : request.rules()) {
            if (rule == null) {
                throw new IllegalArgumentException("批量规则列表中存在空项");
            }
            projectGuard.requireRequestedEnvironment(projectId, rule.environmentId(), AccessLevel.EDIT);
        }
        String key = firstNonBlank(request.idempotencyKey(), idempotencyKey, headerIdempotencyKey);
        return batchService.createBatch(projectId, request.rules(), force, key);
    }

    @PostMapping("/conditions")
    public BatchUpdateResult updateConditions(@PathVariable Long projectId,
                                              @RequestBody BatchConditionsRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量加条件请求体不能为空");
        }
        requireRuleAccess(projectId, request.ruleIds());
        return batchService.updateConditions(projectId, request);
    }

    @PostMapping("/response")
    public BatchUpdateResult updateResponse(@PathVariable Long projectId,
                                            @RequestBody BatchResponseRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量改响应请求体不能为空");
        }
        requireRuleAccess(projectId, request.ruleIds());
        return batchService.updateResponse(projectId, request);
    }

    /** 回滚预览：列出这批「批量加条件 / 批量改响应」每条规则的改前/现在摘要（不写库）. */
    @PostMapping("/undo/preview")
    public BatchUndoPreviewResponse undoPreview(@PathVariable Long projectId,
                                                @RequestBody BatchUndoRequest request) {
        requireBatchId(request);
        return batchService.undoPreview(projectId, request.batchId());
    }

    /** 执行回滚：仅把批量范围内的字段还原为改前快照，批次消耗后不可重复回滚. */
    @PostMapping("/undo")
    public BatchUndoResult undo(@PathVariable Long projectId,
                                @RequestBody BatchUndoRequest request) {
        requireBatchId(request);
        return batchService.undo(projectId, request);
    }

    private void requireBatchId(BatchUndoRequest request) {
        if (request == null || request.batchId() == null || request.batchId().isBlank()) {
            throw new IllegalArgumentException("请提供要回滚的批次号");
        }
    }

    private void requireRuleAccess(Long projectId, java.util.List<Long> ruleIds) {
        if (ruleIds == null || ruleIds.isEmpty()) {
            throw new IllegalArgumentException("请选择至少 1 条规则");
        }
        for (Long ruleId : ruleIds) {
            if (ruleId == null) {
                continue;
            }
            HttpMockRule rule = projectGuard.requireHttpRule(ruleId);
            if (!Objects.equals(projectId, rule.getProjectId())) {
                throw new com.example.mockplatform.common.NotFoundException(
                        "HTTP rule " + ruleId + " not found");
            }
        }
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }
}
