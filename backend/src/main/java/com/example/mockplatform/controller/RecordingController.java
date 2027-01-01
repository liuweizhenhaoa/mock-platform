package com.example.mockplatform.controller;

import com.example.mockplatform.dto.GenerateRuleResult;
import com.example.mockplatform.dto.HarImportRequest;
import com.example.mockplatform.dto.RecordingSettingsView;
import com.example.mockplatform.dto.RecordingToMethodRuleRequest;
import com.example.mockplatform.dto.RecordingsToRulesRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HarImportService;
import com.example.mockplatform.service.RecordingService;
import com.example.mockplatform.service.RecordingToMethodRuleService;
import com.example.mockplatform.service.RecordingsToRulesService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class RecordingController {

    private final RecordingService recordingService;
    private final RecordingsToRulesService recordingsToRulesService;
    private final HarImportService harImportService;
    private final RecordingToMethodRuleService recordingToMethodRuleService;
    private final ProjectGuard projectGuard;

    public RecordingController(RecordingService recordingService,
                               RecordingsToRulesService recordingsToRulesService,
                               HarImportService harImportService,
                               RecordingToMethodRuleService recordingToMethodRuleService,
                               ProjectGuard projectGuard) {
        this.recordingService = recordingService;
        this.recordingsToRulesService = recordingsToRulesService;
        this.harImportService = harImportService;
        this.recordingToMethodRuleService = recordingToMethodRuleService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/recordings")
    public Map<String, Object> list(@PathVariable Long projectId,
                                    @RequestParam(required = false) String environment) {
        Environment resolved = projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        Project project = projectGuard.requireProject(projectId);
        List<MockRecording> items = recordingService.list(project, resolved);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", items);
        body.put("settings", recordingService.settings(project, resolved));
        return body;
    }

    @GetMapping("/projects/{projectId}/recording-settings")
    public RecordingSettingsView settings(@PathVariable Long projectId,
                                          @RequestParam(required = false) String environment) {
        Environment resolved = projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return recordingService.settings(projectGuard.requireProject(projectId), resolved);
    }

    @PutMapping("/projects/{projectId}/recording-settings")
    public RecordingSettingsView updateSettings(@PathVariable Long projectId,
                                                @RequestParam(required = false) String environment,
                                                @RequestBody Map<String, Object> body) {
        Environment resolved = projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        return recordingService.updateSettings(projectGuard.requireProject(projectId), resolved, enabled);
    }

    @DeleteMapping("/recordings/{recordingId}")
    public Map<String, Object> delete(@PathVariable Long recordingId) {
        MockRecording recording = recordingService.require(recordingId);
        projectGuard.requireRequestedEnvironment(recording.getProjectId(),
                recording.getEnvironmentId(), AccessLevel.EDIT);
        return recordingService.delete(recordingId);
    }

    @DeleteMapping("/projects/{projectId}/recordings")
    public Map<String, Object> clear(@PathVariable Long projectId,
                                     @RequestParam(required = false) String environment) {
        Environment resolved = projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        return recordingService.clear(projectId, resolved.getId());
    }

    @PostMapping("/recordings/{recordingId}/generate-rule")
    public GenerateRuleResult generateRule(@PathVariable Long recordingId,
                                           @RequestParam(defaultValue = "false") boolean allowDuplicate) {
        MockRecording recording = recordingService.require(recordingId);
        projectGuard.requireRequestedEnvironment(recording.getProjectId(),
                recording.getEnvironmentId(), AccessLevel.EDIT);
        return recordingService.generateRule(recording, allowDuplicate);
    }

    /**
     * Dry-run preview of the batch conversion: selection, value-pattern redaction, in-batch
     * dedupe and per-recording conflict decisions. Never writes and rejects production envs,
     * exactly like the commit endpoint.
     */
    @PostMapping("/projects/{projectId}/recordings/to-rules/preview")
    public Map<String, Object> toRulesPreview(@PathVariable Long projectId,
                                              @Valid @RequestBody RecordingsToRulesRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        return recordingsToRulesService.preview(projectId, environment, request);
    }

    /** Applies the previewed plan atomically: created rules are disabled drafts. */
    @PostMapping("/projects/{projectId}/recordings/to-rules")
    public Map<String, Object> toRulesCommit(@PathVariable Long projectId,
                                             @Valid @RequestBody RecordingsToRulesRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        return recordingsToRulesService.commit(projectId, environment, request);
    }

    /**
     * HAR 流量文件导入（R27）预检：解析 log.entries、值级脱敏、批内去重与冲突决策，永不写入；
     * 与提交共用同一计划，生产环境拒绝。
     */
    @PostMapping("/projects/{projectId}/recordings/har/preview")
    public Map<String, Object> harPreview(@PathVariable Long projectId,
                                          @Valid @RequestBody HarImportRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        return harImportService.preview(projectId, environment, request);
    }

    /** 应用 HAR 预检计划：单事务落库，新规则一律停用草稿。 */
    @PostMapping("/projects/{projectId}/recordings/har/import")
    public Map<String, Object> harImport(@PathVariable Long projectId,
                                         @Valid @RequestBody HarImportRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        return harImportService.commit(projectId, environment, request);
    }

    /**
     * 录制转方法级规则（R40）预检：校验录制归属与响应体可用性，返回方法规则草稿与冲突提示，
     * 永不写入；生产环境拒绝。
     */
    @PostMapping("/projects/{projectId}/recordings/{recordingId}/method-rule/preview")
    public Map<String, Object> toMethodRulePreview(@PathVariable Long projectId,
                                                   @PathVariable Long recordingId,
                                                   @Valid @RequestBody RecordingToMethodRuleRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        recordingService.require(recordingId);
        return recordingToMethodRuleService.preview(projectId, environment, recordingId, request);
    }

    /** 录制转方法级规则提交：单事务创建 source=RECORDING 的停用草稿，可选幂等键。 */
    @PostMapping("/projects/{projectId}/recordings/{recordingId}/method-rule")
    public Map<String, Object> toMethodRuleCommit(@PathVariable Long projectId,
                                                  @PathVariable Long recordingId,
                                                  @Valid @RequestBody RecordingToMethodRuleRequest request) {
        Environment environment = projectGuard.requireRequestedEnvironment(projectId,
                request.environmentId(), AccessLevel.EDIT);
        recordingService.require(recordingId);
        return recordingToMethodRuleService.commit(projectId, environment, recordingId, request);
    }
}
