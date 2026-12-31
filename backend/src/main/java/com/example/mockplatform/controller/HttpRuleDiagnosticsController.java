package com.example.mockplatform.controller;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleDiagnosticsService;
import com.example.mockplatform.service.HttpRuleDuplicateService;
import com.example.mockplatform.service.HttpRuleExpiryReminderService;
import com.example.mockplatform.service.HttpRuleImpactService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class HttpRuleDiagnosticsController {

    private final HttpRuleDiagnosticsService diagnosticsService;
    private final HttpRuleImpactService impactService;
    private final HttpRuleExpiryReminderService expiryReminderService;
    private final HttpRuleDuplicateService duplicateService;
    private final ProjectGuard projectGuard;

    public HttpRuleDiagnosticsController(HttpRuleDiagnosticsService diagnosticsService,
                                         HttpRuleImpactService impactService,
                                         HttpRuleExpiryReminderService expiryReminderService,
                                         HttpRuleDuplicateService duplicateService,
                                         ProjectGuard projectGuard) {
        this.diagnosticsService = diagnosticsService;
        this.impactService = impactService;
        this.expiryReminderService = expiryReminderService;
        this.duplicateService = duplicateService;
        this.projectGuard = projectGuard;
    }

    /**
     * 过期提醒（R31）：当前环境已过期 / 将在 days 天内过期的生效规则，按责任人分组。
     * days 默认 7，范围 1–90；只读。
     */
    @GetMapping("/projects/{projectId}/http-rules/expiry-reminders")
    public Map<String, Object> expiryReminders(@PathVariable Long projectId,
                                               @RequestParam(required = false) String environment,
                                               @RequestParam(required = false) Integer days) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        int windowDays = days == null ? HttpRuleExpiryReminderService.DEFAULT_WINDOW_DAYS : days;
        if (windowDays < HttpRuleExpiryReminderService.MIN_WINDOW_DAYS
                || windowDays > HttpRuleExpiryReminderService.MAX_WINDOW_DAYS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "days 必须在 " + HttpRuleExpiryReminderService.MIN_WINDOW_DAYS
                            + " 到 " + HttpRuleExpiryReminderService.MAX_WINDOW_DAYS + " 之间");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return expiryReminderService.reminders(projectId, environment.trim(), windowDays);
    }

    @GetMapping("/projects/{projectId}/http-rules/diagnostics")
    public Map<String, Object> diagnostics(@PathVariable Long projectId,
                                           @RequestParam(required = false) String environment) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return diagnosticsService.diagnose(projectId, environment);
    }

    /**
     * 重复规则检测（R33）：当前环境生效规则里的完全重复、被更宽规则遮蔽、响应相同的多副本。
     * 只读；不写调用日志。
     */
    @GetMapping("/projects/{projectId}/http-rules/duplicates")
    public Map<String, Object> duplicates(@PathVariable Long projectId,
                                          @RequestParam(required = false) String environment) {
        if (environment == null || environment.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "environment is required");
        }
        projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return duplicateService.duplicates(projectId, environment.trim());
    }

    /**
     * 影响范围提示（R30）：停用 / 修改 / 删除前先看谁在依赖这条规则——场景引用、同接口接管规则、
     * 近 N 小时命中与最近 trace。只读，不写日志；规则不属于当前项目一律 404。
     */
    @GetMapping("/projects/{projectId}/http-rules/{ruleId}/impact")
    public Map<String, Object> impact(@PathVariable Long projectId,
                                      @PathVariable Long ruleId,
                                      @RequestParam(required = false) Integer hours) {
        int window = hours == null ? HttpRuleImpactService.DEFAULT_WINDOW_HOURS : hours;
        if (window < HttpRuleImpactService.MIN_WINDOW_HOURS || window > HttpRuleImpactService.MAX_WINDOW_HOURS) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "hours 必须在 1 到 168 之间");
        }
        HttpMockRule rule = impactService.requireRule(projectId, ruleId);
        String environmentCode = impactService.environmentCode(rule);
        if (!environmentCode.isBlank()) {
            projectGuard.requireEnvironmentByCodeForRead(projectId, environmentCode);
        }
        return impactService.impact(projectId, rule, environmentCode, window);
    }
}
