package com.example.mockplatform.service;

import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.repository.RuleVersionRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自监控（R36）：一个免登录的只读自检端点，供运维脚本 / 探针轮询。
 * 每项检查独立容错：单项失败不拖垮整个端点，而是把该项标记为 fail 并整体降级为 DEGRADED。
 */
@Service
public class SelfMonitorService {

    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final InvocationLogRepository invocationLogRepository;
    private final RuleVersionRepository versionRepository;
    private final RecycleBinItemRepository recycleBinRepository;

    public SelfMonitorService(ProjectRepository projectRepository,
                              EnvironmentRepository environmentRepository,
                              HttpMockRuleRepository ruleRepository,
                              InvocationLogRepository invocationLogRepository,
                              RuleVersionRepository versionRepository,
                              RecycleBinItemRepository recycleBinRepository) {
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
        this.invocationLogRepository = invocationLogRepository;
        this.versionRepository = versionRepository;
        this.recycleBinRepository = recycleBinRepository;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> selfCheck() {
        Instant now = Instant.now();
        Map<String, Object> checks = new LinkedHashMap<>();
        boolean allOk = true;

        allOk &= putCheck(checks, "database", () -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("projects", projectRepository.count());
            view.put("environments", environmentRepository.count());
            view.put("httpRules", ruleRepository.count());
            return view;
        });
        allOk &= putCheck(checks, "invocationLog", () -> {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("total", invocationLogRepository.count());
            Instant hourAgo = now.minus(Duration.ofHours(1));
            long recent = invocationLogRepository.countByCreatedAtAfter(hourAgo);
            long recentMissed = invocationLogRepository.countByCreatedAtAfterAndMatchedFalse(hourAgo);
            view.put("lastHour", recent);
            view.put("lastHourUnmatched", recentMissed);
            return view;
        });
        allOk &= putCheck(checks, "ruleVersions", () ->
                Map.of("total", versionRepository.count()));
        allOk &= putCheck(checks, "recycleBin", () ->
                Map.of("total", recycleBinRepository.count()));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", allOk ? "UP" : "DEGRADED");
        result.put("service", "mock-platform");
        result.put("checkedAt", now.toString());
        result.put("checks", checks);
        return result;
    }

    private boolean putCheck(Map<String, Object> checks, String name, CheckSupplier supplier) {
        Map<String, Object> view = new LinkedHashMap<>();
        try {
            view.put("status", "ok");
            view.putAll(supplier.get());
            checks.put(name, view);
            return true;
        } catch (Exception ex) {
            view.put("status", "fail");
            view.put("error", ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            checks.put(name, view);
            return false;
        }
    }

    @FunctionalInterface
    private interface CheckSupplier {
        Map<String, Object> get();
    }
}
