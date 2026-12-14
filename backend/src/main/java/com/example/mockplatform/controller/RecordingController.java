package com.example.mockplatform.controller;

import com.example.mockplatform.dto.GenerateRuleResult;
import com.example.mockplatform.dto.RecordingSettingsView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.RecordingService;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class RecordingController {

    private final RecordingService recordingService;
    private final ProjectGuard projectGuard;

    public RecordingController(RecordingService recordingService, ProjectGuard projectGuard) {
        this.recordingService = recordingService;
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
}
