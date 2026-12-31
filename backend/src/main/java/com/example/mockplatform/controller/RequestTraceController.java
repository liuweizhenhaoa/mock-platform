package com.example.mockplatform.controller;

import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.RequestTraceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 请求级追踪解释（R28）：按追踪号还原一次请求「命中了哪条规则 / 为何未命中」，只读。
 */
@RestController
@RequestMapping("/api")
public class RequestTraceController {

    private final RequestTraceService traceService;
    private final ProjectGuard projectGuard;

    public RequestTraceController(RequestTraceService traceService, ProjectGuard projectGuard) {
        this.traceService = traceService;
        this.projectGuard = projectGuard;
    }

    @GetMapping("/projects/{projectId}/trace/{traceId}")
    public Map<String, Object> explain(@PathVariable Long projectId, @PathVariable String traceId) {
        List<String> scoped = projectGuard.hasFullEnvironmentAccess(projectId)
                ? null : projectGuard.accessibleEnvironmentCodes(projectId);
        return traceService.explain(projectId, traceId, scoped);
    }
}
