package com.example.mockplatform.controller;

import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ActivityService;
import com.example.mockplatform.service.CollaborationService;
import com.example.mockplatform.service.RuleHistoryService;
import com.example.mockplatform.service.RuleRecycleService;
import org.springframework.data.domain.Page;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Collaboration, active-rule, activity, version and recycle-bin endpoints. Every route is scoped
 * to a project; rule-level lookups additionally verify the rule belongs to that project.
 */
@RestController
@RequestMapping("/api/projects/{projectId}")
public class CollaborationController {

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
        projectGuard.requireProject(projectId);
        return collaborationService.activeRules(projectId, environment);
    }

    @PostMapping("/emergency-stop")
    public Map<String, Object> emergencyStop(@PathVariable Long projectId,
                                             @RequestParam(required = false) String environment) {
        projectGuard.requireProject(projectId);
        return collaborationService.emergencyStop(projectId, environment);
    }

    @PostMapping("/emergency-restore")
    public Map<String, Object> emergencyRestore(@PathVariable Long projectId,
                                                @RequestParam(required = false) String environment) {
        projectGuard.requireProject(projectId);
        return collaborationService.emergencyRestore(projectId, environment);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/request-disable")
    public ActivityEvent requestDisable(@PathVariable Long projectId,
                                        @PathVariable String resourceType,
                                        @PathVariable Long ruleId,
                                        @RequestBody(required = false) Map<String, String> body) {
        projectGuard.requireProject(projectId);
        return collaborationService.requestDisable(projectId, resourceType, ruleId,
                body == null ? null : body.get("reason"));
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/enable")
    public Map<String, Object> enable(@PathVariable Long projectId,
                                      @PathVariable String resourceType,
                                      @PathVariable Long ruleId,
                                      @RequestParam(required = false) Integer minutes,
                                      @RequestParam(defaultValue = "false") boolean permanent) {
        projectGuard.requireProject(projectId);
        return collaborationService.setRuleState(projectId, resourceType, ruleId, true, minutes, null, permanent);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/disable")
    public Map<String, Object> disable(@PathVariable Long projectId,
                                       @PathVariable String resourceType,
                                       @PathVariable Long ruleId,
                                       @RequestParam(required = false) String reason) {
        projectGuard.requireProject(projectId);
        return collaborationService.setRuleState(projectId, resourceType, ruleId, false, null, reason, false);
    }

    @GetMapping("/activity")
    public Page<ActivityEvent> activity(@PathVariable Long projectId,
                                        @RequestParam(required = false) String environment,
                                        @RequestParam(required = false) String actor,
                                        @RequestParam(required = false) String action,
                                        @RequestParam(required = false) String resourceType,
                                        @RequestParam(defaultValue = "0") int page,
                                        @RequestParam(defaultValue = "20") int size) {
        projectGuard.requireProject(projectId);
        return activityService.list(projectId, environment, actor, action, resourceType, page, size);
    }

    @GetMapping("/recycle")
    public List<Map<String, Object>> recycle(@PathVariable Long projectId) {
        projectGuard.requireProject(projectId);
        return recycleService.list(projectId);
    }

    @PostMapping("/recycle/{itemId}/restore")
    public Map<String, Object> restore(@PathVariable Long projectId, @PathVariable Long itemId) {
        projectGuard.requireProject(projectId);
        return recycleService.restore(projectId, itemId);
    }

    @DeleteMapping("/recycle/{itemId}")
    public void purge(@PathVariable Long projectId, @PathVariable Long itemId) {
        projectGuard.requireProject(projectId);
        recycleService.purge(projectId, itemId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions")
    public List<Map<String, Object>> versions(@PathVariable Long projectId,
                                              @PathVariable String resourceType,
                                              @PathVariable Long ruleId) {
        projectGuard.requireProject(projectId);
        return historyService.list(projectId, resourceType, ruleId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}")
    public Map<String, Object> version(@PathVariable Long projectId,
                                       @PathVariable String resourceType,
                                       @PathVariable Long ruleId,
                                       @PathVariable Long versionId) {
        projectGuard.requireProject(projectId);
        return historyService.detail(projectId, resourceType, ruleId, versionId);
    }

    @GetMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}/diff")
    public Map<String, Object> diff(@PathVariable Long projectId,
                                    @PathVariable String resourceType,
                                    @PathVariable Long ruleId,
                                    @PathVariable Long versionId,
                                    @RequestParam(required = false) Long against) {
        projectGuard.requireProject(projectId);
        return historyService.diff(projectId, resourceType, ruleId, versionId, against);
    }

    @PostMapping("/rules/{resourceType}/{ruleId}/versions/{versionId}/rollback")
    public Map<String, Object> rollback(@PathVariable Long projectId,
                                        @PathVariable String resourceType,
                                        @PathVariable Long ruleId,
                                        @PathVariable Long versionId) {
        projectGuard.requireProject(projectId);
        return historyService.rollback(projectId, resourceType, ruleId, versionId);
    }
}
