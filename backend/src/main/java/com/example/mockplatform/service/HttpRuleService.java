package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

@Service
public class HttpRuleService {

    public static final String RESOURCE_TYPE = "HTTP_RULE";
    private static final long DEFAULT_TTL_SECONDS = 24L * 3600;

    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "ANY");
    private static final Set<String> BODY_MATCH_TYPES = Set.of("NONE", "EXACT", "CONTAINS", "JSON");
    private static final int MAX_BODY_MATCH_VALUE = 1024 * 1024;

    private final HttpMockRuleRepository ruleRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;
    private final RuleVersionService versionService;
    private final RecycleBinItemRepository recycleRepository;

    public HttpRuleService(HttpMockRuleRepository ruleRepository,
                           ProjectService projectService,
                           JsonSupport jsonSupport,
                           ActivityService activityService,
                           RuleVersionService versionService,
                           RecycleBinItemRepository recycleRepository) {
        this.ruleRepository = ruleRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
        this.versionService = versionService;
        this.recycleRepository = recycleRepository;
    }

    @Transactional(readOnly = true)
    public List<HttpMockRule> list(Long projectId, String environmentCode) {
        projectService.get(projectId);
        if (environmentCode == null || environmentCode.isBlank()) {
            return ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId);
        }
        Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
        return ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId);
    }

    @Transactional
    public HttpMockRule create(Long projectId, HttpRuleRequest request) {
        return create(projectId, request, false, null);
    }

    @Transactional
    public HttpMockRule create(Long projectId, HttpRuleRequest request, boolean skipConflict, String summary) {
        return createInternal(projectId, request, skipConflict, summary, ActivityService.ACTION_CREATED);
    }

    /** Recreates a deleted rule from its recycle snapshot, recorded as RESTORED. */
    @Transactional
    public HttpMockRule restore(Long projectId, HttpRuleRequest request, String summary) {
        return createInternal(projectId, request, true, summary, ActivityService.ACTION_RESTORED);
    }

    private HttpMockRule createInternal(Long projectId, HttpRuleRequest request, boolean skipConflict,
                                        String summary, String action) {
        projectService.get(projectId);
        HttpMockRule rule = new HttpMockRule();
        rule.setProjectId(projectId);
        apply(rule, projectId, request, null);
        if (!skipConflict) {
            requireNoConflict(rule, null);
        }
        ruleRepository.save(rule);
        recordChange(rule, action, summary, null);
        return rule;
    }

    @Transactional
    public HttpMockRule update(Long ruleId, HttpRuleRequest request) {
        return update(ruleId, request, false, null);
    }

    @Transactional
    public HttpMockRule update(Long ruleId, HttpRuleRequest request, boolean skipConflict, String summary) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        apply(rule, rule.getProjectId(), request, rule.getEnvironmentId());
        if (!skipConflict) {
            requireNoConflict(rule, ruleId);
        }
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_UPDATED, summary, null);
        return rule;
    }

    /**
     * Quick enable/disable from logs or the active panel. Applies no conflict check and does not
     * touch the rule configuration.
     */
    @Transactional
    public HttpMockRule setState(Long ruleId, boolean enabled, Instant expiresAt, String summary) {
        return setStateInternal(ruleId, enabled, expiresAt,
                enabled ? ActivityService.ACTION_ENABLED : ActivityService.ACTION_DISABLED, summary);
    }

    @Transactional
    public HttpMockRule expire(Long ruleId) {
        return setStateInternal(ruleId, false, null, ActivityService.ACTION_EXPIRED, "到期自动停用");
    }

    private HttpMockRule setStateInternal(Long ruleId, boolean enabled, Instant expiresAt,
                                          String action, String summary) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        boolean wasEnabled = rule.isEnabled();
        Instant previousExpiry = rule.getExpiresAt();
        rule.setEnabled(enabled);
        // Expiry keeps the elapsed timestamp for audit; a human enable passes its own value.
        if (!ActivityService.ACTION_EXPIRED.equals(action)) {
            rule.setExpiresAt(expiresAt);
        }
        ruleRepository.save(rule);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("previousEnabled", wasEnabled);
        extra.put("previousExpiresAt", previousExpiry == null ? null : previousExpiry.toString());
        recordChange(rule, action, summary, extra);
        return rule;
    }

    @Transactional
    public Long delete(Long ruleId) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        RecycleBinItem item = new RecycleBinItem();
        item.setProjectId(rule.getProjectId());
        item.setEnvironmentId(rule.getEnvironmentId());
        item.setResourceType(RESOURCE_TYPE);
        item.setResourceId(rule.getId());
        item.setResourceName(rule.getName());
        item.setSnapshot(versionService.snapshotJson(toRequest(rule)));
        item.setDeletedBy(AuditSupport.currentActor());
        recycleRepository.save(item);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("method", rule.getMethod());
        detail.put("path", rule.getPath());
        detail.put("recycleItemId", item.getId());
        activityService.record(rule.getProjectId(), rule.getEnvironmentId(), ActivityService.ACTION_DELETED,
                RESOURCE_TYPE, rule.getId(), rule.getName(),
                "删除 HTTP 规则「" + rule.getName() + "」", detail);
        ruleRepository.delete(rule);
        return item.getId();
    }

    public HttpRuleRequest snapshotOf(HttpMockRule rule) {
        return toRequest(rule);
    }

    private void apply(HttpMockRule rule, Long projectId, HttpRuleRequest request,
                       Long existingEnvironmentId) {
        String method = request.method().trim().toUpperCase(Locale.ROOT);
        if (!ALLOWED_METHODS.contains(method)) {
            throw new IllegalArgumentException("Unsupported HTTP method: " + request.method());
        }
        String path = request.path().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        rule.setName(request.name());
        rule.setPath(path);
        rule.setMethod(method);
        rule.setMatchHeaders(toJson(request.matchHeaders()));
        rule.setMatchQuery(toJson(request.matchQuery()));
        rule.setSourceIps(IpMatcher.normalize(request.sourceIps()));
        applyBodyMatch(rule, request);
        rule.setStatusCode(request.statusCode() == null ? 200 : request.statusCode());
        rule.setContentType(isBlank(request.contentType()) ? "application/json" : request.contentType());
        rule.setResponseBody(request.responseBody() == null ? "" : request.responseBody());
        rule.setResponseHeaders(ResponseHeaderPolicy.validateAndSanitize(request.responseHeaders()));
        rule.setDelayMs(request.delayMs() == null ? 0 : request.delayMs());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        rule.setEnabled(request.enabled() == null || request.enabled());
        applyExpiry(rule, request);
        // Rules are always bound to exactly one environment. Omitting environmentId selects the
        // project default; an explicit value must belong to the same project.
        Long environmentId;
        if (request.environmentId() != null) {
            environmentId = projectService.requireProjectEnvironment(projectId, request.environmentId()).getId();
        } else if (existingEnvironmentId != null) {
            // Updating without environmentId must not silently move a rule to the default.
            environmentId = existingEnvironmentId;
        } else {
            environmentId = projectService.ensureDefaultEnvironment(projectId).getId();
        }
        rule.setEnvironmentId(environmentId);
    }

    /**
     * New rules in a shared environment are short-lived by default (24h). Updates that omit both
     * fields keep the current expiry, and imports/seeds explicitly request a permanent rule.
     */
    private void applyExpiry(HttpMockRule rule, HttpRuleRequest request) {
        if (Boolean.TRUE.equals(request.permanent())) {
            rule.setExpiresAt(null);
        } else if (request.expiresAt() != null) {
            rule.setExpiresAt(request.expiresAt());
        } else if (rule.getId() == null) {
            rule.setExpiresAt(Instant.now().plusSeconds(DEFAULT_TTL_SECONDS));
        }
    }

    private void requireNoConflict(HttpMockRule candidate, Long ignoreId) {
        String actor = AuditSupport.currentActor();
        List<Map<String, Object>> conflicts = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        candidate.getProjectId(), candidate.getEnvironmentId())
                .stream()
                .filter(other -> !Objects.equals(other.getId(), ignoreId))
                .filter(other -> candidate.getMethod().equals(other.getMethod()))
                .filter(other -> candidate.getPath().equals(other.getPath()))
                .filter(other -> !actor.equals(ownerOf(other)))
                .map(other -> {
                    Map<String, Object> conflict = new LinkedHashMap<>();
                    conflict.put("ruleId", other.getId());
                    conflict.put("ruleName", other.getName());
                    conflict.put("owner", ownerOf(other));
                    conflict.put("method", other.getMethod());
                    conflict.put("path", other.getPath());
                    conflict.put("enabled", other.isEnabled());
                    conflict.put("expiresAt", other.getExpiresAt());
                    return conflict;
                })
                .toList();
        if (!conflicts.isEmpty()) {
            throw new ConflictException(
                    "同一环境下已存在他人创建的相同方法+路径规则，请确认是否仍然创建", conflicts);
        }
    }

    private void recordChange(HttpMockRule rule, String action, String versionSummary,
                              Map<String, Object> extra) {
        var version = versionService.record(rule.getProjectId(), rule.getEnvironmentId(), RESOURCE_TYPE,
                rule.getId(), toRequest(rule), versionSummary, null);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("method", rule.getMethod());
        detail.put("path", rule.getPath());
        detail.put("environmentId", rule.getEnvironmentId());
        detail.put("enabled", rule.isEnabled());
        detail.put("expiresAt", rule.getExpiresAt());
        detail.put("version", version.getVersionNumber());
        detail.put("versionSummary", version.getSummary());
        if (extra != null) {
            detail.putAll(extra);
        }
        String verb = switch (action) {
            case ActivityService.ACTION_CREATED -> "创建";
            case ActivityService.ACTION_UPDATED -> "更新";
            case ActivityService.ACTION_ENABLED -> "启用";
            case ActivityService.ACTION_DISABLED -> "停用";
            case ActivityService.ACTION_EXPIRED -> "到期自动停用";
            case ActivityService.ACTION_RESTORED -> "恢复";
            default -> "变更";
        };
        activityService.record(rule.getProjectId(), rule.getEnvironmentId(), action, RESOURCE_TYPE,
                rule.getId(), rule.getName(),
                verb + " HTTP 规则「" + rule.getName() + "」（" + rule.getMethod() + " " + rule.getPath() + "）",
                detail);
    }

    private String ownerOf(HttpMockRule rule) {
        return rule.getCreatedBy() == null || rule.getCreatedBy().isBlank()
                ? AuditSupport.LOCAL_ACTOR : rule.getCreatedBy();
    }

    private HttpRuleRequest toRequest(HttpMockRule rule) {
        return new HttpRuleRequest(
                rule.getName(), rule.getPath(), rule.getMethod(),
                jsonSupport.readStringMap(rule.getMatchHeaders()),
                jsonSupport.readStringMap(rule.getMatchQuery()),
                rule.getBodyMatchType(), rule.getBodyMatchValue(),
                rule.getStatusCode(), rule.getContentType(), rule.getResponseBody(),
                rule.getResponseHeaders(), rule.getDelayMs(), rule.getPriority(),
                rule.isEnabled(), rule.getEnvironmentId(), rule.getExpiresAt(),
                rule.getExpiresAt() == null, rule.getSourceIps());
    }

    private void applyBodyMatch(HttpMockRule rule, HttpRuleRequest request) {
        String type = request.bodyMatchType() == null || request.bodyMatchType().isBlank()
                ? "NONE" : request.bodyMatchType().trim().toUpperCase(Locale.ROOT);
        if (!BODY_MATCH_TYPES.contains(type)) {
            throw new IllegalArgumentException(
                    "bodyMatchType must be one of NONE, EXACT, CONTAINS, JSON");
        }
        if ("NONE".equals(type)) {
            rule.setBodyMatchType("NONE");
            rule.setBodyMatchValue(null);
            return;
        }
        String value = request.bodyMatchValue();
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("bodyMatchValue must not be blank when bodyMatchType is " + type);
        }
        if (value.length() > MAX_BODY_MATCH_VALUE) {
            throw new IllegalArgumentException(
                    "bodyMatchValue must be at most " + MAX_BODY_MATCH_VALUE + " characters");
        }
        if ("JSON".equals(type)) {
            jsonSupport.requireValidJson(value, "bodyMatchValue");
        }
        rule.setBodyMatchType(type);
        rule.setBodyMatchValue(value);
    }

    private String toJson(Map<String, String> map) {
        return (map == null || map.isEmpty()) ? null : jsonSupport.write(map);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
