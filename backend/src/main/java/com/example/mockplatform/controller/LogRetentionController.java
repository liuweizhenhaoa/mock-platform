package com.example.mockplatform.controller;

import com.example.mockplatform.entity.LogRetentionRun;
import com.example.mockplatform.security.CurrentUser;
import com.example.mockplatform.service.LogRetentionService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Operator entry points for invocation-log retention. Both routes are admin-only; the manual
 * cleanup is idempotent and is also useful on an isolated instance where the daily cron has not
 * run yet.
 */
@RestController
@RequestMapping("/api/maintenance/logs")
public class LogRetentionController {

    private final LogRetentionService retentionService;

    public LogRetentionController(LogRetentionService retentionService) {
        this.retentionService = retentionService;
    }

    @GetMapping("/retention")
    public Map<String, Object> retention() {
        CurrentUser.requireAdmin();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("retentionDays", retentionService.retentionDays());
        body.put("batchSize", retentionService.batchSize());
        body.put("idempotencyTtlHours", retentionService.idempotencyTtlHours());
        body.put("scheduledEnabled", retentionService.scheduledEnabled());
        body.put("runs", retentionService.recentRuns());
        return body;
    }

    @PostMapping("/cleanup")
    public LogRetentionRun cleanup() {
        CurrentUser.requireAdmin();
        return retentionService.cleanup(LogRetentionRun.TRIGGER_MANUAL);
    }
}
