package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentMigrateRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.repository.CacheEntryRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One-shot environment migration: re-points the hand-made HTTP and method rules of one environment
 * at another environment code, optionally creating that target first. Unlike {@link
 * EnvironmentCloneService} (which copies), this moves ownership, so the source keeps only what the
 * migration deliberately refuses to touch: probe-reported annotation rules, MQ rules and cache
 * values. Those stay behind and are counted in the response instead of being silently dragged into
 * the new environment, because annotation rules follow the agent's own environment binding and MQ
 * topics are project-level containers.
 */
@Service
public class EnvironmentMigrateService {

    private final ProjectService projectService;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqRuleRepository mqRuleRepository;
    private final CacheEntryRepository cacheEntryRepository;
    private final ActivityService activityService;

    public EnvironmentMigrateService(ProjectService projectService,
                                     EnvironmentRepository environmentRepository,
                                     HttpMockRuleRepository httpRuleRepository,
                                     MethodMockRuleRepository methodRuleRepository,
                                     MqRuleRepository mqRuleRepository,
                                     CacheEntryRepository cacheEntryRepository,
                                     ActivityService activityService) {
        this.projectService = projectService;
        this.environmentRepository = environmentRepository;
        this.httpRuleRepository = httpRuleRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.cacheEntryRepository = cacheEntryRepository;
        this.activityService = activityService;
    }

    @Transactional
    public Map<String, Object> migrate(Environment source, EnvironmentMigrateRequest request) {
        Long projectId = source.getProjectId();
        projectService.get(projectId);
        String targetCode = request == null || request.targetCode() == null
                ? "" : request.targetCode().trim();
        if (targetCode.isEmpty()) {
            throw new IllegalArgumentException("迁移需要提供目标环境编码 targetCode");
        }
        if (targetCode.equalsIgnoreCase(source.getCode())) {
            throw new IllegalArgumentException("目标环境编码不能与源环境相同");
        }
        // dryRun is the default: an unprepared caller must not move rules by hitting the endpoint
        // with a missing flag.
        boolean dryRun = request == null || request.dryRun() == null || request.dryRun();

        Environment existingTarget = environmentRepository
                .findByProjectIdAndCode(projectId, targetCode).orElse(null);
        boolean targetCreated = false;
        Environment target = existingTarget;
        if (target == null) {
            if (Environment.isProductionCode(targetCode)) {
                throw new IllegalArgumentException("生产环境不接受规则迁移");
            }
            if (!dryRun) {
                String name = request.name() == null || request.name().isBlank()
                        ? targetCode : request.name().trim();
                target = projectService.createEnvironment(projectId,
                        new EnvironmentRequest(targetCode, name, source.getDescription(), false));
                targetCreated = true;
            }
        } else if (target.isProduction()) {
            throw new IllegalArgumentException("生产环境不接受规则迁移");
        }

        List<HttpMockRule> httpRules = httpRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, source.getId());
        List<MethodMockRule> allMethods = methodRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, source.getId());
        List<MethodMockRule> methodRules = allMethods.stream()
                .filter(rule -> !AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource()))
                .toList();
        long excludedAnnotationMethods = allMethods.size() - methodRules.size();
        long excludedMqRules = mqRuleRepository.countByEnvironmentId(source.getId());
        long excludedCacheEntries = cacheEntryRepository.countByEnvironmentId(source.getId());

        // Shadow report uses the batch-preview notion of "same interface already answered in the
        // target": same method + same path (HTTP) or same class#method (method rules). Coexistence
        // is legal on this platform, so this informs the preview instead of blocking the move.
        List<Map<String, Object>> conflicts = new ArrayList<>();
        if (target != null) {
            Set<String> targetHttpKeys = new HashSet<>();
            for (HttpMockRule rule : httpRuleRepository
                    .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, target.getId())) {
                targetHttpKeys.add(rule.getMethod() + " " + rule.getPath());
            }
            for (HttpMockRule rule : httpRules) {
                if (targetHttpKeys.contains(rule.getMethod() + " " + rule.getPath())) {
                    conflicts.add(conflictRow("HTTP", rule.getId(), rule.getName(),
                            rule.getMethod() + " " + rule.getPath()));
                }
            }
            Set<String> targetMethodKeys = new HashSet<>();
            for (MethodMockRule rule : methodRuleRepository
                    .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, target.getId())) {
                targetMethodKeys.add(rule.getClassName() + "#" + rule.getMethodName());
            }
            for (MethodMockRule rule : methodRules) {
                if (targetMethodKeys.contains(rule.getClassName() + "#" + rule.getMethodName())) {
                    conflicts.add(conflictRow("METHOD", rule.getId(), rule.getClassName()
                            + "#" + rule.getMethodName(),
                            rule.getClassName() + "#" + rule.getMethodName()));
                }
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("dryRun", dryRun);
        payload.put("sourceEnvironmentId", source.getId());
        payload.put("sourceCode", source.getCode());
        payload.put("targetCode", targetCode);
        payload.put("targetExists", target != null);
        payload.put("targetCreated", targetCreated);
        payload.put("migratedHttp", httpRules.size());
        payload.put("migratedMethod", methodRules.size());
        payload.put("migratedTotal", httpRules.size() + methodRules.size());
        payload.put("conflicts", conflicts);
        Map<String, Object> excluded = new LinkedHashMap<>();
        excluded.put("annotationMethodRules", excludedAnnotationMethods);
        excluded.put("mqRules", excludedMqRules);
        excluded.put("cacheEntries", excludedCacheEntries);
        payload.put("excluded", excluded);

        if (dryRun || (httpRules.isEmpty() && methodRules.isEmpty())) {
            return payload;
        }

        Long targetId = target.getId();
        httpRules.forEach(rule -> rule.setEnvironmentId(targetId));
        methodRules.forEach(rule -> rule.setEnvironmentId(targetId));
        httpRuleRepository.saveAll(httpRules);
        methodRuleRepository.saveAll(methodRules);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("sourceCode", source.getCode());
        detail.put("targetCode", targetCode);
        detail.put("targetCreated", targetCreated);
        detail.put("migratedHttp", httpRules.size());
        detail.put("migratedMethod", methodRules.size());
        detail.put("conflictCount", conflicts.size());
        detail.put("excluded", excluded);
        activityService.record(projectId, source.getId(), ActivityService.ACTION_ENV_MIGRATED,
                "ENVIRONMENT", source.getId(), source.getCode(),
                "环境「" + source.getName() + "」一键迁移：手工规则 "
                        + (httpRules.size() + methodRules.size()) + " 条迁往「" + targetCode + "」"
                        + (excludedAnnotationMethods + excludedMqRules + excludedCacheEntries > 0
                            ? "（注解/MQ/缓存共 " + (excludedAnnotationMethods + excludedMqRules
                                + excludedCacheEntries) + " 项留在原环境）" : ""),
                detail);
        return payload;
    }

    private Map<String, Object> conflictRow(String type, Long ruleId, String name, String target) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("type", type);
        row.put("ruleId", ruleId);
        row.put("name", name);
        row.put("target", target);
        row.put("note", "目标环境已有同接口规则，迁移后按优先级共存，注意遮蔽");
        return row;
    }
}
