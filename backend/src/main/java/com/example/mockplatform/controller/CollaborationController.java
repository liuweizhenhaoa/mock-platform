package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EmergencyRestoreRequest;
import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ActivityCsvWriter;
import com.example.mockplatform.service.ActivityService;
import com.example.mockplatform.service.CollaborationService;
import com.example.mockplatform.service.RuleHistoryService;
import com.example.mockplatform.service.RuleRecycleService;
import org.springframework.data.domain.Page;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Collaboration, active-rule, activity, version and recycle-bin endpoints. Every route is scoped
 * to a project; rule-level lookups additionally verify the rule belongs to that project.
 */
@RestController
@RequestMapping("/api/projects/{projectId}")
public class CollaborationController {

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final CollaborationService collaborationService;
    private final ActivityService activityService;
    private final RuleHistoryService historyService;
    private final RuleRecycleService recycleService;
    private final ProjectGuard projectGuard;

    public CollaborationController(CollaborationService collaborationService,
                                   ActivityService activityService,
                                   RuleHistoryService historyService,
                                   RuleRecycleService recycleService,
                                   ProjectGuard projectGuard) {
        this.collaborationService = collaborationService;
        this.activityService = activityService;
        this.historyService = historyService;
        this.recycleService = recycleService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/active-rules")
    public Map<String, Object> activeRules(@PathVariable Long projectId,
                                           @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return collaborationService.activeRules(projectId, environment);
    }

    @PostMapping("/emergency-stop")
    public Map<String, Object> emergencyStop(@PathVariable Long projectId,
                                             @RequestParam(required = false) String environment) {
        projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        return collaborationService.emergencyStop(projectId, environment);
    }

    @PostMapping("/emergency-restore")
    public Map<String, Object> emergencyRestore(@PathVariable Long projectId,
                                                @RequestParam(required = false) String environment,
                                                @RequestBody(required = false) EmergencyRestoreRequest body) {
        projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        return collaborationService.emergencyRestore(projectId, environment, body);
    }

    /** Paged legacy candidate list backing the "load the rest" affordance in the restore dialog. */
    @GetMapping("/emergency-restore/candidates")
    public Map<String, Object> emergencyCandidates(@PathVariable Long projectId,
                                                   @RequestParam(required = false) String environment,
                                                   @RequestParam(defaultValue = "0") int page,
                                                   @RequestParam(defaultValue = "50") int size) {
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return collaborationService.emergencyCandidates(projectId, environment, page, size);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/request-disable")
    public ActivityEvent requestDisable(@PathVariable Long projectId,
                                        @PathVariable String resourceType,
                                        @PathVariable Long ruleId,
                                        @RequestBody(required = false) Map<String, String> body) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.VIEW);
        return collaborationService.requestDisable(projectId, resourceType, ruleId,
                body == null ? null : body.get("reason"));
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/enable")
    public Map<String, Object> enable(@PathVariable Long projectId,
                                      @PathVariable String resourceType,
                                      @PathVariable Long ruleId,
                                      @RequestParam(required = false) Integer minutes,
                                      @RequestParam(defaultValue = "false") boolean permanent) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.EDIT);
        return collaborationService.setRuleState(projectId, resourceType, ruleId, true, minutes, null, permanent);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/disable")
    public Map<String, Object> disable(@PathVariable Long projectId,
                                       @PathVariable String resourceType,
                                       @PathVariable Long ruleId,
                                       @RequestParam(required = false) String reason) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.EDIT);
        return collaborationService.setRuleState(projectId, resourceType, ruleId, false, null, reason, false);
    }

    @GetMapping("/activity/export")
    public ResponseEntity<byte[]> exportActivity(@PathVariable Long projectId,
                                                 @RequestParam(required = false) String environment,
                                                 @RequestParam(required = false) String actor,
                                                 @RequestParam(required = false) String action,
                                                 @RequestParam(required = false) String resourceType,
                                                 @RequestParam(required = false) Instant from,
                                                 @RequestParam(required = false) Instant to) {
        ActivityService.ActivityExport export;
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            export = activityService.export(projectId, environment, actor, action, resourceType,
                    from, to);
        } else if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            export = activityService.exportScoped(projectId,
                    projectGuard.accessibleEnvironmentIds(projectId), actor, action, resourceType,
                    from, to);
        } else {
            export = activityService.export(projectId, null, actor, action, resourceType, from, to);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(new MediaType("text", "csv", StandardCharsets.UTF_8));
        headers.setContentDisposition(ContentDisposition.attachment()
                .filename("activity-" + projectId + "-"
                        + LocalDateTime.now().format(FILE_TIME) + ".csv", StandardCharsets.UTF_8)
                .build());
        headers.set("X-Export-Count", String.valueOf(export.rows().size()));
        headers.set("X-Export-Truncated", String.valueOf(export.truncated()));
        return new ResponseEntity<>(ActivityCsvWriter.write(export.rows()), headers, HttpStatus.OK);
    }

    @GetMapping("/activity")
    public Page<ActivityEvent> activity(@PathVariable Long projectId,
                                        @RequestParam(required = false) String environment,
                                        @RequestParam(required = false) String actor,
                                        @RequestParam(required = false) String action,
                                        @RequestParam(required = false) String resourceType,
                                        @RequestParam(required = false) Instant from,
                                        @RequestParam(required = false) Instant to,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            return activityService.list(projectId, environment, actor, action, resourceType,
                    from, to, page, size);
        }
        if (!projectGuard.hasFullEnvironmentAccess(projectId)) {
            return activityService.listScoped(projectId, projectGuard.accessibleEnvironmentIds(projectId),
                    actor, action, resourceType, from, to, page, size);
        }
        return activityService.list(projectId, null, actor, action, resourceType, from, to,
                page, size);
    }

    @GetMapping("/recycle")
    public List<Map<String, Object>> recycle(@PathVariable Long projectId) {
        List<Map<String, Object>> items = recycleService.list(projectId);
        return projectGuard.filterByAccessibleEnvironment(projectId, items,
                item -> (Long) item.get("environmentId"));
    }

    @PostMapping("/recycle/{itemId}/restore")
    public Map<String, Object> restore(@PathVariable Long projectId, @PathVariable Long itemId) {
        projectGuard.requireRecycleItem(projectId, itemId, AccessLevel.EDIT);
        return recycleService.restore(projectId, itemId);
    }

    @DeleteMapping("/recycle/{itemId}")
    public void purge(@PathVariable Long projectId, @PathVariable Long itemId) {
        projectGuard.requireRecycleItem(projectId, itemId, AccessLevel.EDIT);
        recycleService.purge(projectId, itemId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions")
    public List<Map<String, Object>> versions(@PathVariable Long projectId,
                                              @PathVariable String resourceType,
                                              @PathVariable Long ruleId) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.VIEW);
        return historyService.list(projectId, resourceType, ruleId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}")
    public Map<String, Object> version(@PathVariable Long projectId,
                                       @PathVariable String resourceType,
                                       @PathVariable Long ruleId,
                                       @PathVariable Long versionId) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.VIEW);
        return historyService.detail(projectId, resourceType, ruleId, versionId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}/diff")
    public Map<String, Object> diff(@PathVariable Long projectId,
                                    @PathVariable String resourceType,
                                    @PathVariable Long ruleId,
                                    @PathVariable Long versionId,
                                    @RequestParam(required = false) Long against) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.VIEW);
        return historyService.diff(projectId, resourceType, ruleId, versionId, against);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}/rollback")
    public Map<String, Object> rollback(@PathVariable Long projectId,
                                        @PathVariable String resourceType,
                                        @PathVariable Long ruleId,
                                        @PathVariable Long versionId) {
        projectGuard.requireRuleAccess(projectId, resourceType, ruleId, AccessLevel.EDIT);
        return historyService.rollback(projectId, resourceType, ruleId, versionId);
    }
}
