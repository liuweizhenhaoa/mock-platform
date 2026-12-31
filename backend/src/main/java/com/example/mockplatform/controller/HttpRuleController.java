package com.example.mockplatform.controller;

import com.example.mockplatform.dto.HttpRuleCloneRequest;
import com.example.mockplatform.dto.HttpRuleOwnerRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleHitStatsService;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.HitTrendService;
import com.example.mockplatform.service.ResponseSequenceService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class HttpRuleController {

    private final HttpRuleService ruleService;
    private final ProjectGuard projectGuard;
    private final ResponseSequenceService sequenceService;
    private final HttpRuleHitStatsService hitStatsService;
    private final HitTrendService hitTrendService;

    public HttpRuleController(HttpRuleService ruleService, ProjectGuard projectGuard,
                              ResponseSequenceService sequenceService,
                              HttpRuleHitStatsService hitStatsService,
                              HitTrendService hitTrendService) {
        this.ruleService = ruleService;
        this.projectGuard = projectGuard;
        this.sequenceService = sequenceService;
        this.hitStatsService = hitStatsService;
        this.hitTrendService = hitTrendService;
    }

    @GetMapping("/projects/{projectId}/http-rules")
    public List<HttpMockRule> list(@PathVariable Long projectId,
                                   @RequestParam(required = false) String environment) {
        if (environment != null && !environment.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
            return ruleService.list(projectId, environment);
        }
        return projectGuard.filterByAccessibleEnvironment(projectId,
                ruleService.list(projectId, null), HttpMockRule::getEnvironmentId);
    }

    /**
     * Recent hit statistics per rule and per interface, read from the invocation logs. The environment
     * is required because logs are only meaningful per environment, and the same VIEW guard as the rule
     * list applies, so another user's private environment stays invisible here too.
     */
    @GetMapping("/projects/{projectId}/http-rules/hit-stats")
    public Map<String, Object> hitStats(@PathVariable Long projectId,
                                        @RequestParam(required = false) String environment,
                                        @RequestParam(required = false) Long environmentId,
                                        @RequestParam(required = false) Integer hours) {
        String code = environment == null || environment.isBlank() ? null : environment.trim();
        if (code == null && environmentId != null) {
            code = projectGuard.requireEnvironment(environmentId).getCode();
        }
        if (code == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        if (hours != null && (hours < HttpRuleHitStatsService.MIN_WINDOW_HOURS
                || hours > HttpRuleHitStatsService.MAX_WINDOW_HOURS)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "hours must be between " + HttpRuleHitStatsService.MIN_WINDOW_HOURS
                            + " and " + HttpRuleHitStatsService.MAX_WINDOW_HOURS);
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, code);
        return hitStatsService.stats(projectId, code, hours);
    }

    /**
     * Zero-filled hit/miss/fault buckets over the window, for the workbench trend panels. Read-guarded
     * exactly like {@code /hit-stats} — same environment access, nothing a private environment's owner
     * could not already see. Drill filters ({@code ruleIds}/{@code paths}) are optional lists capped
     * by the service's own bound.
     */
    @GetMapping("/projects/{projectId}/http-rules/hit-trend")
    public Map<String, Object> hitTrend(@PathVariable Long projectId,
                                        @RequestParam(required = false) String environment,
                                        @RequestParam(required = false) Long environmentId,
                                        @RequestParam(defaultValue = "hour") String granularity,
                                        @RequestParam(required = false) Integer hours,
                                        @RequestParam(required = false) List<Long> ruleIds,
                                        @RequestParam(required = false) List<String> paths) {
        String code = environment == null || environment.isBlank() ? null : environment.trim();
        if (code == null && environmentId != null) {
            code = projectGuard.requireEnvironment(environmentId).getCode();
        }
        if (code == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        String granularityRaw = granularity == null ? "" : granularity.trim().toLowerCase();
        if (!granularityRaw.equals("hour") && !granularityRaw.equals("minute")
                && !granularityRaw.equals("day")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "granularity must be hour, minute or day");
        }
        if (hours != null && (hours < HttpRuleHitStatsService.MIN_WINDOW_HOURS
                || hours > HttpRuleHitStatsService.MAX_WINDOW_HOURS)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "hours must be between " + HttpRuleHitStatsService.MIN_WINDOW_HOURS
                            + " and " + HttpRuleHitStatsService.MAX_WINDOW_HOURS);
        }
        if (ruleIds != null && ruleIds.size() > HitTrendService.MAX_FILTER_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "ruleIds 最多 " + HitTrendService.MAX_FILTER_SIZE + " 个");
        }
        if (paths != null && paths.size() > HitTrendService.MAX_FILTER_SIZE) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "paths 最多 " + HitTrendService.MAX_FILTER_SIZE + " 条");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, code);
        return hitTrendService.trend(projectId, code, HitTrendService.Granularity.from(granularityRaw),
                hours == null ? HttpRuleHitStatsService.DEFAULT_WINDOW_HOURS : hours, ruleIds, paths);
    }

    @PostMapping("/projects/{projectId}/http-rules")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule create(@PathVariable Long projectId, @Valid @RequestBody HttpRuleRequest request,
                               @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireRequestedEnvironment(projectId, request.environmentId(), AccessLevel.EDIT);
        return ruleService.create(projectId, request, force, null);
    }

    @PutMapping("/http-rules/{ruleId}")
    public HttpMockRule update(@PathVariable Long ruleId, @Valid @RequestBody HttpRuleRequest request,
                               @RequestParam(defaultValue = "false") boolean force) {
        projectGuard.requireHttpRule(ruleId);
        return ruleService.update(ruleId, request, force, null);
    }

    /**
     * 设置 / 清除规则责任人（R31）。只改治理字段，不写版本快照；空串或 null 表示清除。
     * 允许在生产环境维护（责任人不是 Mock 行为），仍需该环境的 EDIT 权限。
     */
    @PutMapping("/http-rules/{ruleId}/owner")
    public HttpMockRule updateOwner(@PathVariable Long ruleId,
                                    @Valid @RequestBody HttpRuleOwnerRequest request) {
        projectGuard.requireHttpRule(ruleId);
        return ruleService.setOwner(ruleId, request.owner());
    }

    /** Copies a rule; the copy is disabled by default and may target another environment. */
    @PostMapping("/http-rules/{ruleId}/clone")
    @ResponseStatus(HttpStatus.CREATED)
    public HttpMockRule clone(@PathVariable Long ruleId,
                              @Valid @RequestBody(required = false) HttpRuleCloneRequest request) {
        HttpMockRule source = projectGuard.requireHttpRule(ruleId);
        Long targetEnvironmentId = request == null ? null : request.environmentId();
        projectGuard.requireRequestedEnvironment(source.getProjectId(),
                targetEnvironmentId == null ? source.getEnvironmentId() : targetEnvironmentId,
                AccessLevel.EDIT);
        return ruleService.clone(ruleId, request == null ? new HttpRuleCloneRequest(null, null, null) : request);
    }

    @GetMapping("/http-rules/{ruleId}/sequence")
    public Map<String, Object> sequenceState(@PathVariable Long ruleId) {
        return sequenceService.state(projectGuard.requireHttpRule(ruleId));
    }

    /** Clears the in-memory call counter; the sequence steps themselves are untouched. */
    @PostMapping("/http-rules/{ruleId}/sequence/reset")
    public Map<String, Object> resetSequence(@PathVariable Long ruleId) {
        return sequenceService.reset(projectGuard.requireHttpRule(ruleId));
    }

    @DeleteMapping("/http-rules/{ruleId}")
    public Map<String, Object> delete(@PathVariable Long ruleId) {
        projectGuard.requireHttpRule(ruleId);
        return Map.of("recycleItemId", ruleService.delete(ruleId));
    }
}
