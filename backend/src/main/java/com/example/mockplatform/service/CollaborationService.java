package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Environment-scoped views used by the overview, the active-mock panel and the emergency switch.
 */
@Service
public class CollaborationService {

    private static final long EXPIRING_SOON_SECONDS = 600;

    private final ProjectService projectService;
    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqRuleRepository mqRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final InvocationLogRepository logRepository;
    private final ActivityService activityService;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;

    public CollaborationService(ProjectService projectService,
                                HttpMockRuleRepository httpRuleRepository,
                                MethodMockRuleRepository methodRuleRepository,
                                MqRuleRepository mqRuleRepository,
                                MqTopicRepository mqTopicRepository,
                                InvocationLogRepository logRepository,
                                ActivityService activityService,
                                HttpRuleService httpRuleService,
                                MethodRuleService methodRuleService,
                                MqService mqService) {
        this.projectService = projectService;
        this.httpRuleRepository = httpRuleRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.logRepository = logRepository;
        this.activityService = activityService;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> activeRules(Long projectId, String environmentCode) {
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        Instant now = Instant.now();
        String actor = AuditSupport.currentActor();

        List<HttpMockRule> httpRules = httpRuleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        projectId, environment.getId()).stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();
        List<MethodMockRule> methodRules = methodRuleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        projectId, environment.getId()).stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();

        Map<Long, Instant> httpHits = lastHits(projectId, environment.getCode(), "HTTP");
        Map<Long, Instant> methodHits = lastHits(projectId, environment.getCode(), "METHOD");

        List<Map<String, Object>> rules = new ArrayList<>();
        httpRules.forEach(rule -> rules.add(activeEntry("HTTP", rule.getId(), rule.getName(),
                ownerOf(rule.getCreatedBy()), rule.getCreatedAt(), rule.getUpdatedAt(),
                rule.getExpiresAt(), httpHits.get(rule.getId()),
                rule.getMethod() + " " + rule.getPath(), rule.isEnabled(),
                AnnotationRuleService.SOURCE_MANUAL, null, null, actor, now)));
        methodRules.forEach(rule -> rules.add(activeEntry("METHOD", rule.getId(), methodLabel(rule),
                ownerOf(rule.getCreatedBy()), rule.getCreatedAt(), rule.getUpdatedAt(),
                rule.getExpiresAt(), methodHits.get(rule.getId()),
                rule.getClassName() + "#" + rule.getMethodName(), rule.isEnabled(),
                sourceOf(rule), rule.getAnnotationKey(), rule.getAgentId(), actor, now)));

        long notMine = rules.stream().filter(entry -> Boolean.TRUE.equals(entry.get("notMine"))).count();
        long expiring = rules.stream().filter(entry -> Boolean.TRUE.equals(entry.get("expiringSoon"))).count();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environmentId", environment.getId());
        payload.put("environmentCode", environment.getCode());
        payload.put("activeCount", rules.size());
        payload.put("notMineCount", notMine);
        payload.put("expiringSoonCount", expiring);
        payload.put("rules", rules);
        return payload;
    }

    /**
     * Disables every currently active HTTP and method rule in one environment. One aggregate
     * activity event is written; individual rule configuration is untouched.
     */
    @Transactional
    public Map<String, Object> emergencyStop(Long projectId, String environmentCode) {
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        Instant now = Instant.now();
        List<HttpMockRule> httpRules = httpRuleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        projectId, environment.getId()).stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();
        List<MethodMockRule> methodRules = methodRuleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        projectId, environment.getId()).stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();
        httpRules.forEach(rule -> rule.setEnabled(false));
        methodRules.forEach(rule -> rule.setEnabled(false));
        httpRuleRepository.saveAll(httpRules);
        methodRuleRepository.saveAll(methodRules);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("environmentId", environment.getId());
        detail.put("environmentCode", environment.getCode());
        detail.put("httpDisabled", httpRules.size());
        detail.put("methodDisabled", methodRules.size());
        detail.put("totalDisabled", httpRules.size() + methodRules.size());
        activityService.record(projectId, environment.getId(), ActivityService.ACTION_EMERGENCY_STOP,
                "ENVIRONMENT", environment.getId(), environment.getCode(),
                "环境「" + environment.getName() + "」应急全停：停用 "
                        + (httpRules.size() + methodRules.size()) + " 条生效中的 Mock", detail);
        return detail;
    }

    @Transactional
    public ActivityEvent requestDisable(Long projectId, String resourceType, Long ruleId, String reason) {
        projectService.get(projectId);
        String type = normalizeType(resourceType);
        Object rule = findRule(projectId, type, ruleId);
        String name = ruleName(type, rule);
        String owner = ownerOf(ruleOwner(rule));
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("owner", owner);
        detail.put("reason", reason == null || reason.isBlank() ? null : reason.trim());
        detail.put("target", ruleTarget(type, rule));
        return activityService.record(projectId, ruleEnvironmentId(type, rule),
                ActivityService.ACTION_REQUESTED_DISABLE, type, ruleId, name,
                "申请停用 " + type + " 规则「" + name + "」（owner: " + owner + "）", detail);
    }

    @Transactional
    public Map<String, Object> setRuleState(Long projectId, String resourceType, Long ruleId,
                                            boolean enabled, Integer minutes, String reason,
                                            boolean permanent) {
        String type = normalizeType(resourceType);
        projectService.get(projectId);
        Instant expiresAt = !enabled || permanent ? null : Instant.now().plus(Duration.ofMinutes(
                minutes == null || minutes <= 0 ? 60 : Math.min(minutes, 7 * 24 * 60)));
        String summary = enabled
                ? (permanent ? "启用规则（永久）"
                : "临时开启 " + (minutes == null || minutes <= 0 ? 60 : minutes) + " 分钟")
                : "停用规则" + (reason == null || reason.isBlank() ? "" : "：" + reason.trim());
        switch (type) {
            case HttpRuleService.RESOURCE_TYPE -> {
                HttpMockRule rule = httpRuleRepository.findById(ruleId)
                        .filter(item -> projectId.equals(item.getProjectId()))
                        .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
                Instant target = enabled ? expiresAt : rule.getExpiresAt();
                HttpMockRule saved = httpRuleService.setState(ruleId, enabled, target, summary);
                return statePayload(type, saved.getId(), saved.isEnabled(), saved.getExpiresAt());
            }
            case MethodRuleService.RESOURCE_TYPE -> {
                MethodMockRule rule = methodRuleRepository.findById(ruleId)
                        .filter(item -> projectId.equals(item.getProjectId()))
                        .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
                Instant target = enabled ? expiresAt : rule.getExpiresAt();
                MethodMockRule saved = methodRuleService.setState(ruleId, enabled, target, summary);
                return statePayload(type, saved.getId(), saved.isEnabled(), saved.getExpiresAt());
            }
            case MqService.RESOURCE_TYPE -> {
                MqRule rule = mqRuleRepository.findById(ruleId)
                        .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
                MqTopic topic = mqTopicRepository.findById(rule.getTopicId())
                        .orElseThrow(() -> new NotFoundException("MQ topic " + rule.getTopicId() + " not found"));
                if (!projectId.equals(topic.getProjectId())) {
                    throw new NotFoundException("MQ rule " + ruleId + " not found");
                }
                Instant target = enabled ? expiresAt : rule.getExpiresAt();
                MqRule saved = mqService.setState(ruleId, enabled, target, summary);
                return statePayload(type, saved.getId(), saved.isEnabled(), saved.getExpiresAt());
            }
            default -> throw new IllegalArgumentException("Unsupported rule type: " + resourceType);
        }
    }

    private Object findRule(Long projectId, String type, Long ruleId) {
        return switch (type) {
            case HttpRuleService.RESOURCE_TYPE -> httpRuleRepository.findById(ruleId)
                    .filter(item -> projectId.equals(item.getProjectId()))
                    .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
            case MethodRuleService.RESOURCE_TYPE -> methodRuleRepository.findById(ruleId)
                    .filter(item -> projectId.equals(item.getProjectId()))
                    .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
            case MqService.RESOURCE_TYPE -> {
                MqRule rule = mqRuleRepository.findById(ruleId)
                        .orElseThrow(() -> new NotFoundException("MQ rule " + ruleId + " not found"));
                MqTopic topic = mqTopicRepository.findById(rule.getTopicId())
                        .orElseThrow(() -> new NotFoundException("MQ topic " + rule.getTopicId() + " not found"));
                if (!projectId.equals(topic.getProjectId())) {
                    throw new NotFoundException("MQ rule " + ruleId + " not found");
                }
                yield rule;
            }
            default -> throw new IllegalArgumentException("Unsupported rule type: " + type);
        };
    }

    private Map<String, Object> activeEntry(String type, Long id, String name, String owner,
                                            Instant createdAt, Instant updatedAt, Instant expiresAt,
                                            Instant lastHitAt, String target, boolean enabled,
                                            String source, String annotationKey, String agentId,
                                            String actor, Instant now) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("type", type);
        entry.put("ruleId", id);
        entry.put("name", name);
        entry.put("owner", owner);
        entry.put("target", target);
        entry.put("enabled", enabled);
        entry.put("hasSource", source != null && !source.isBlank());
        entry.put("source", source);
        entry.put("annotationKey", annotationKey);
        entry.put("agentId", agentId);
        entry.put("createdAt", createdAt);
        entry.put("updatedAt", updatedAt);
        entry.put("expiresAt", expiresAt);
        Long remaining = expiresAt == null ? null
                : Math.max(0, Duration.between(now, expiresAt).getSeconds());
        entry.put("remainingSeconds", remaining);
        entry.put("expiringSoon", remaining != null && remaining <= EXPIRING_SOON_SECONDS);
        entry.put("lastHitAt", lastHitAt);
        entry.put("notMine", !actor.equals(owner));
        return entry;
    }

    private Map<Long, Instant> lastHits(Long projectId, String environmentCode, String type) {
        Map<Long, Instant> result = new LinkedHashMap<>();
        for (Object[] row : logRepository.lastHitByRule(projectId, type, environmentCode)) {
            result.put((Long) row[0], (Instant) row[1]);
        }
        return result;
    }

    private String methodLabel(MethodMockRule rule) {
        String value = rule.getArgMatchValue();
        return rule.getMethodName() + " [" + rule.getArgMatchType()
                + (value == null || value.isBlank() ? "" : "=" + value) + "]";
    }

    private String sourceOf(MethodMockRule rule) {
        return rule.getSource() == null || rule.getSource().isBlank()
                ? AnnotationRuleService.SOURCE_MANUAL : rule.getSource();
    }

    private Map<String, Object> statePayload(String type, Long id, boolean enabled, Instant expiresAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("ruleId", id);
        payload.put("enabled", enabled);
        payload.put("expiresAt", expiresAt);
        return payload;
    }

    private String normalizeType(String resourceType) {
        if (resourceType == null) {
            throw new IllegalArgumentException("Unsupported rule type: null");
        }
        String type = resourceType.trim().toUpperCase();
        switch (type) {
            case "HTTP" -> type = HttpRuleService.RESOURCE_TYPE;
            case "METHOD" -> type = MethodRuleService.RESOURCE_TYPE;
            case "MQ" -> type = MqService.RESOURCE_TYPE;
            default -> { }
        }
        if (!HttpRuleService.RESOURCE_TYPE.equals(type) && !MethodRuleService.RESOURCE_TYPE.equals(type)
                && !MqService.RESOURCE_TYPE.equals(type)) {
            throw new IllegalArgumentException("Unsupported rule type: " + resourceType);
        }
        return type;
    }

    private String ruleName(String type, Object rule) {
        return switch (type) {
            case HttpRuleService.RESOURCE_TYPE -> ((HttpMockRule) rule).getName();
            case MethodRuleService.RESOURCE_TYPE -> methodLabel((MethodMockRule) rule);
            default -> ((MqRule) rule).getName();
        };
    }

    private String ruleTarget(String type, Object rule) {
        return switch (type) {
            case HttpRuleService.RESOURCE_TYPE ->
                    ((HttpMockRule) rule).getMethod() + " " + ((HttpMockRule) rule).getPath();
            case MethodRuleService.RESOURCE_TYPE ->
                    ((MethodMockRule) rule).getClassName() + "#" + ((MethodMockRule) rule).getMethodName();
            default -> {
                MqRule mqRule = (MqRule) rule;
                String topicName = mqTopicRepository.findById(mqRule.getTopicId())
                        .map(MqTopic::getName).orElse("?");
                yield "MQ topic " + topicName;
            }
        };
    }

    private Long ruleEnvironmentId(String type, Object rule) {
        return switch (type) {
            case HttpRuleService.RESOURCE_TYPE -> ((HttpMockRule) rule).getEnvironmentId();
            case MethodRuleService.RESOURCE_TYPE -> ((MethodMockRule) rule).getEnvironmentId();
            default -> null;
        };
    }

    private String ruleOwner(Object rule) {
        if (rule instanceof HttpMockRule httpRule) {
            return httpRule.getCreatedBy();
        }
        if (rule instanceof MethodMockRule methodRule) {
            return methodRule.getCreatedBy();
        }
        if (rule instanceof MqRule mqRule) {
            return mqRule.getCreatedBy();
        }
        return null;
    }

    private String ownerOf(String createdBy) {
        return createdBy == null || createdBy.isBlank() ? AuditSupport.LOCAL_ACTOR : createdBy;
    }
}
