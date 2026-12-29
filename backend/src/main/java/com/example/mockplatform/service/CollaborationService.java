package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.EmergencyRestoreRequest;
import com.example.mockplatform.entity.ActivityEvent;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.repository.ActivityEventRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.security.AuditSupport;
import com.fasterxml.jackson.databind.JsonNode;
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
    /** Clock granularity allowance between the recorded stop instant and rule rows touched by it. */
    private static final long LEGACY_STOP_TOLERANCE_MS = 500;
    private static final int LEGACY_CANDIDATE_LIMIT = 50;

    private final ProjectService projectService;
    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqRuleRepository mqRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final InvocationLogRepository logRepository;
    private final ActivityService activityService;
    private final ActivityEventRepository activityEventRepository;
    private final JsonSupport jsonSupport;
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
                                ActivityEventRepository activityEventRepository,
                                JsonSupport jsonSupport,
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
        this.activityEventRepository = activityEventRepository;
        this.jsonSupport = jsonSupport;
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
        RestorePlan restorePlan = restorePlan(projectId, environment);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environmentId", environment.getId());
        payload.put("environmentCode", environment.getCode());
        payload.put("activeCount", rules.size());
        payload.put("notMineCount", notMine);
        payload.put("expiringSoonCount", expiring);
        payload.put("lastEmergencyStop", restorePlan == null ? null
                : restoreSummary(restorePlan, projectId, environment));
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
        // Exact membership is recorded so a later "restore" only re-enables this batch.
        detail.put("httpRuleIds", httpRules.stream().map(HttpMockRule::getId).toList());
        detail.put("methodRuleIds", methodRules.stream().map(MethodMockRule::getId).toList());
        activityService.record(projectId, environment.getId(), ActivityService.ACTION_EMERGENCY_STOP,
                "ENVIRONMENT", environment.getId(), environment.getCode(),
                "环境「" + environment.getName() + "」应急全停：停用 "
                        + (httpRules.size() + methodRules.size()) + " 条生效中的 Mock", detail);
        return detail;
    }

    @Transactional
    public Map<String, Object> emergencyRestore(Long projectId, String environmentCode) {
        return emergencyRestore(projectId, environmentCode, null);
    }

    /**
     * Re-enables only the rules disabled by the most recent emergency stop in this environment.
     * Rules that were already disabled, deleted or have expired in the meantime are left alone.
     * When the caller confirms an explicit id list (legacy stops without recorded membership), only
     * those rules are re-enabled after they pass the same safety filters as the recorded batch.
     */
    @Transactional
    public Map<String, Object> emergencyRestore(Long projectId, String environmentCode,
                                                EmergencyRestoreRequest request) {
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        boolean confirmed = request != null
                && ((!empty(request.httpRuleIds())) || (!empty(request.methodRuleIds())));
        if (confirmed) {
            return restoreConfirmedBatch(projectId, environment, request);
        }
        RestorePlan plan = restorePlan(projectId, environment);
        int restoredHttp = plan == null ? 0 : plan.httpRules.size();
        int restoredMethod = plan == null ? 0 : plan.methodRules.size();
        int totalRestored = restoredHttp + restoredMethod;
        int stoppedTotal = plan == null ? 0 : plan.stoppedTotal;
        int skipped = Math.max(0, stoppedTotal - totalRestored);

        if (totalRestored > 0) {
            plan.httpRules.forEach(rule -> rule.setEnabled(true));
            plan.methodRules.forEach(rule -> rule.setEnabled(true));
            httpRuleRepository.saveAll(plan.httpRules);
            methodRuleRepository.saveAll(plan.methodRules);

            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("environmentId", environment.getId());
            detail.put("environmentCode", environment.getCode());
            detail.put("restoredHttp", restoredHttp);
            detail.put("restoredMethod", restoredMethod);
            detail.put("totalRestored", totalRestored);
            detail.put("skipped", skipped);
            detail.put("stopActivityId", plan.event.getId());
            detail.put("stoppedAt", plan.event.getCreatedAt());
            activityService.record(projectId, environment.getId(),
                    ActivityService.ACTION_EMERGENCY_RESTORED,
                    "ENVIRONMENT", environment.getId(), environment.getCode(),
                    "环境「" + environment.getName() + "」解除应急全停：恢复 "
                            + totalRestored + " 条 Mock" + (skipped > 0 ? "（跳过 " + skipped + " 条）" : ""),
                    detail);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environmentId", environment.getId());
        payload.put("environmentCode", environment.getCode());
        payload.put("restoredHttp", restoredHttp);
        payload.put("restoredMethod", restoredMethod);
        payload.put("totalRestored", totalRestored);
        payload.put("skipped", skipped);
        payload.put("stoppedTotal", stoppedTotal);
        payload.put("stopActivityId", plan == null ? null : plan.event.getId());
        return payload;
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

    private RestorePlan restorePlan(Long projectId, Environment environment) {
        return activityEventRepository
                .findFirstByProjectIdAndEnvironmentIdAndActionOrderByIdDesc(
                        projectId, environment.getId(), ActivityService.ACTION_EMERGENCY_STOP)
                .map(event -> {
                    JsonNode detail = jsonSupport.readTreeStrictOrNull(event.getDetail());
                    List<Long> httpIds = ids(detail, "httpRuleIds");
                    List<Long> methodIds = ids(detail, "methodRuleIds");
                    int declared = detail != null && detail.hasNonNull("totalDisabled")
                            ? detail.get("totalDisabled").asInt() : 0;
                    int stoppedTotal = Math.max(declared, httpIds.size() + methodIds.size());
                    // Older stops were recorded before exact rule ids were stored, so their batch
                    // cannot be restored automatically even though the count is known.
                    boolean tracked = detail != null && (detail.has("httpRuleIds") || detail.has("methodRuleIds"));
                    Instant now = Instant.now();

                    List<HttpMockRule> restorableHttp = new ArrayList<>();
                    for (Long id : httpIds) {
                        httpRuleRepository.findById(id)
                                .filter(rule -> projectId.equals(rule.getProjectId()))
                                .filter(rule -> environment.getId().equals(rule.getEnvironmentId()))
                                .filter(rule -> !rule.isEnabled())
                                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                                .ifPresent(restorableHttp::add);
                    }
                    List<MethodMockRule> restorableMethod = new ArrayList<>();
                    for (Long id : methodIds) {
                        methodRuleRepository.findById(id)
                                .filter(rule -> projectId.equals(rule.getProjectId()))
                                .filter(rule -> environment.getId().equals(rule.getEnvironmentId()))
                                .filter(rule -> !rule.isEnabled())
                                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                                .filter(rule -> !AnnotationRuleService.STATE_ORPHANED
                                        .equals(rule.getAnnotationState()))
                                .filter(rule -> !AnnotationRuleService.SOURCE_ANNOTATION
                                        .equals(rule.getSource())
                                        || Boolean.TRUE.equals(rule.getAnnotationConfirmed()))
                                .ifPresent(restorableMethod::add);
                    }
                    return new RestorePlan(event, restorableHttp, restorableMethod, stoppedTotal, tracked);
                })
                .orElse(null);
    }

    private List<Long> ids(JsonNode detail, String field) {
        if (detail == null || !detail.has(field) || !detail.get(field).isArray()) {
            return List.of();
        }
        List<Long> result = new ArrayList<>();
        for (JsonNode node : detail.get(field)) {
            if (node.isNumber()) {
                result.add(node.asLong());
            }
        }
        return result;
    }

    private Map<String, Object> restoreSummary(RestorePlan plan, Long projectId, Environment environment) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("activityId", plan.event.getId());
        summary.put("stoppedAt", plan.event.getCreatedAt());
        summary.put("stoppedTotal", plan.stoppedTotal);
        summary.put("restoreableCount", plan.httpRules.size() + plan.methodRules.size());
        summary.put("tracked", plan.tracked);
        if (!plan.tracked) {
            // A pre-upgrade stop saved no membership, so offer an inferred, user-confirmed batch
            // instead of dead-ending the operator with "enable one by one".
            List<Map<String, Object>> all =
                    legacyCandidateRows(projectId, environment, plan.event.getCreatedAt());
            List<Map<String, Object>> preview = limitPerCategory(all, LEGACY_CANDIDATE_LIMIT);
            summary.put("candidates", preview);
            summary.put("candidatesCount", preview.size());
            // The preview is capped per category so one huge environment cannot bloat every panel
            // poll; the console pages through the remainder via GET /emergency-restore/candidates.
            summary.put("candidatesTotal", all.size());
            summary.put("candidatesHttpTotal", countCandidateType(all, "HTTP"));
            summary.put("candidatesMethodTotal", countCandidateType(all, "METHOD"));
            summary.put("candidatesTruncated", preview.size() < all.size());
        }
        return summary;
    }

    private record RestorePlan(ActivityEvent event, List<HttpMockRule> httpRules,
                               List<MethodMockRule> methodRules, int stoppedTotal, boolean tracked) {
    }

    /**
     * Rules that are still disabled and were last touched no later than the stop: exactly what a
     * pre-upgrade emergency stop could have switched off, plus anything the owner had stopped on
     * their own before it. The console presents these as confirmable candidates, never as an
     * automatic batch. No per-category cap here — callers either trim a preview or page over it.
     */
    private List<Map<String, Object>> legacyCandidateRows(Long projectId, Environment environment,
                                                          Instant stoppedAt) {
        Instant cutoff = stoppedAt.plusMillis(LEGACY_STOP_TOLERANCE_MS);
        Instant now = Instant.now();
        List<Map<String, Object>> out = new ArrayList<>();
        for (HttpMockRule rule : httpRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId())) {
            if (rule.isEnabled() || (rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now))
                    || rule.getUpdatedAt() == null || rule.getUpdatedAt().isAfter(cutoff)) {
                continue;
            }
            out.add(candidateRow("HTTP", rule.getId(), rule.getName(),
                    rule.getMethod() + " " + rule.getPath(), rule.getUpdatedAt()));
        }
        for (MethodMockRule rule : methodRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId())) {
            if (rule.isEnabled() || (rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now))
                    || rule.getUpdatedAt() == null || rule.getUpdatedAt().isAfter(cutoff)
                    || AnnotationRuleService.STATE_ORPHANED.equals(rule.getAnnotationState())
                    || (AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                        && !Boolean.TRUE.equals(rule.getAnnotationConfirmed()))) {
                continue;
            }
            out.add(candidateRow("METHOD", rule.getId(),
                    rule.getClassName() + "#" + rule.getMethodName(),
                    rule.getClassName() + "#" + rule.getMethodName(), rule.getUpdatedAt()));
        }
        return out;
    }

    /** Keeps at most {@code limit} rows of each category, preserving the overall HTTP-then-METHOD order. */
    private List<Map<String, Object>> limitPerCategory(List<Map<String, Object>> rows, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        int http = 0;
        int method = 0;
        for (Map<String, Object> row : rows) {
            if ("HTTP".equals(row.get("type"))) {
                if (++http > limit) {
                    continue;
                }
            } else if (++method > limit) {
                continue;
            }
            out.add(row);
        }
        return out;
    }

    private long countCandidateType(List<Map<String, Object>> rows, String type) {
        return rows.stream().filter(row -> type.equals(row.get("type"))).count();
    }

    /**
     * Paged view over the full legacy candidate list, so a stop that swept past the 50-per-category
     * preview can still be reviewed and confirmed in the console. Tracked (post-upgrade) stops carry
     * exact membership and need no confirmation batch, so they page back empty with tracked=true.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> emergencyCandidates(Long projectId, String environmentCode,
                                                   int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("页码需从 0 开始");
        }
        if (size < 1 || size > 200) {
            throw new IllegalArgumentException("每页候选数量需在 1-200 之间");
        }
        projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        ActivityEvent stop = lastStopEvent(projectId, environment);
        JsonNode detail = stop == null ? null : jsonSupport.readTreeStrictOrNull(stop.getDetail());
        boolean tracked = detail != null && (detail.has("httpRuleIds") || detail.has("methodRuleIds"));
        List<Map<String, Object>> rows = stop == null || tracked
                ? List.of()
                : legacyCandidateRows(projectId, environment, stop.getCreatedAt());
        int from = (int) Math.min((long) page * size, rows.size());
        int to = Math.min(from + size, rows.size());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("stopExists", stop != null);
        payload.put("tracked", tracked);
        payload.put("stoppedAt", stop == null ? null : stop.getCreatedAt());
        payload.put("page", page);
        payload.put("size", size);
        payload.put("totalElements", rows.size());
        payload.put("httpTotal", countCandidateType(rows, "HTTP"));
        payload.put("methodTotal", countCandidateType(rows, "METHOD"));
        payload.put("content", new ArrayList<>(rows.subList(from, to)));
        return payload;
    }

    private Map<String, Object> candidateRow(String type, Long ruleId, String name, String target,
                                             Instant updatedAt) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("type", type);
        row.put("ruleId", ruleId);
        row.put("name", name);
        row.put("target", target);
        row.put("updatedAt", updatedAt);
        return row;
    }

    private ActivityEvent lastStopEvent(Long projectId, Environment environment) {
        return activityEventRepository.findFirstByProjectIdAndEnvironmentIdAndActionOrderByIdDesc(
                projectId, environment.getId(), ActivityService.ACTION_EMERGENCY_STOP).orElse(null);
    }

    private Map<String, Object> restoreConfirmedBatch(Long projectId, Environment environment,
                                                      EmergencyRestoreRequest request) {
        Instant now = Instant.now();
        ActivityEvent stop = lastStopEvent(projectId, environment);
        // Same pre-stop cut-off the candidate list used: anything edited after the preview must not
        // be resurrected through the legacy batch.
        Instant cutoff = (stop == null ? now : stop.getCreatedAt()).plusMillis(LEGACY_STOP_TOLERANCE_MS);
        List<HttpMockRule> http = new ArrayList<>();
        int skipped = 0;
        for (Long id : orEmpty(request.httpRuleIds())) {
            HttpMockRule found = httpRuleRepository.findById(id)
                    .filter(rule -> projectId.equals(rule.getProjectId()))
                    .filter(rule -> environment.getId().equals(rule.getEnvironmentId()))
                    .filter(rule -> !rule.isEnabled())
                    .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                    .filter(rule -> rule.getUpdatedAt() == null || !rule.getUpdatedAt().isAfter(cutoff))
                    .orElse(null);
            if (found == null) {
                skipped++;
            } else {
                http.add(found);
            }
        }
        List<MethodMockRule> method = new ArrayList<>();
        for (Long id : orEmpty(request.methodRuleIds())) {
            MethodMockRule found = methodRuleRepository.findById(id)
                    .filter(rule -> projectId.equals(rule.getProjectId()))
                    .filter(rule -> environment.getId().equals(rule.getEnvironmentId()))
                    .filter(rule -> !rule.isEnabled())
                    .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                    .filter(rule -> !AnnotationRuleService.STATE_ORPHANED
                            .equals(rule.getAnnotationState()))
                    .filter(rule -> !AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                            || Boolean.TRUE.equals(rule.getAnnotationConfirmed()))
                    .filter(rule -> rule.getUpdatedAt() == null || !rule.getUpdatedAt().isAfter(cutoff))
                    .orElse(null);
            if (found == null) {
                skipped++;
            } else {
                method.add(found);
            }
        }
        int total = http.size() + method.size();
        if (total > 0) {
            http.forEach(rule -> rule.setEnabled(true));
            method.forEach(rule -> rule.setEnabled(true));
            httpRuleRepository.saveAll(http);
            methodRuleRepository.saveAll(method);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("environmentId", environment.getId());
            detail.put("environmentCode", environment.getCode());
            detail.put("restoredHttp", http.size());
            detail.put("restoredMethod", method.size());
            detail.put("totalRestored", total);
            detail.put("skipped", skipped);
            detail.put("manualBatch", true);
            detail.put("stopActivityId", stop == null ? null : stop.getId());
            activityService.record(projectId, environment.getId(),
                    ActivityService.ACTION_EMERGENCY_RESTORED,
                    "ENVIRONMENT", environment.getId(), environment.getCode(),
                    "环境「" + environment.getName() + "」解除应急全停：确认恢复 " + total + " 条 Mock"
                            + (skipped > 0 ? "（跳过 " + skipped + " 条）" : ""),
                    detail);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("environmentId", environment.getId());
        payload.put("environmentCode", environment.getCode());
        payload.put("restoredHttp", http.size());
        payload.put("restoredMethod", method.size());
        payload.put("totalRestored", total);
        payload.put("skipped", skipped);
        payload.put("manualBatch", true);
        payload.put("stopActivityId", stop == null ? null : stop.getId());
        return payload;
    }

    private static List<Long> orEmpty(List<Long> ids) {
        return ids == null ? List.of() : ids;
    }

    private static boolean empty(List<Long> ids) {
        return ids == null || ids.isEmpty();
    }

    private Map<String, Object> activeEntry(String type, Long id, String name, String owner,                                            Instant createdAt, Instant updatedAt, Instant expiresAt,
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
            default -> ((MqRule) rule).getEnvironmentId();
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
