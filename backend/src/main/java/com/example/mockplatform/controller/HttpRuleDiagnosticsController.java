package com.example.mockplatform.controller;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.HttpRuleDiagnosticsService;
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
    private final ProjectGuard projectGuard;

    public HttpRuleDiagnosticsController(HttpRuleDiagnosticsService diagnosticsService,
                                         HttpRuleImpactService impactService,
                                         ProjectGuard projectGuard) {
        this.diagnosticsService = diagnosticsService;
        this.impactService = impactService;
        this.projectGuard = projectGuard;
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
