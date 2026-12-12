package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentHttpRule;
import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.HttpRuleCloneRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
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
    private static final int MAX_TARGET_HOST_LENGTH = 255;
    /** host, optional *. wildcard, optional :port. */
    private static final java.util.regex.Pattern TARGET_HOST_PATTERN = java.util.regex.Pattern.compile(
            "^(\\*\\.)?[a-z0-9]([a-z0-9._-]*[a-z0-9])?(:[0-9]{1,5})?$");
    /** Bracketed IPv6 literal, optionally followed by :port. */
    private static final java.util.regex.Pattern TARGET_HOST_IPV6_PATTERN = java.util.regex.Pattern.compile(
            "^\\[([0-9a-f:.]+)](?::([0-9]{1,5}))?$");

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

    /**
     * Rules an agent may apply to outbound HTTP calls. Only enabled, unexpired rules with a
     * targetHost are returned: a rule without one is reachable solely through the platform's
     * {@code /mock/**} entry and must never cause the agent to rewrite a business request.
     */
    @Transactional(readOnly = true)
    public List<AgentHttpRule> rulesForAgent(Project project, String environmentCode) {
        var environment = projectService.resolveEnvironment(project.getId(), environmentCode);
        if (environment.isProduction()) {
            // The agent must not receive any rule it could apply in production.
            return List.of();
        }
        Long environmentId = environment.getId();
        Instant now = Instant.now();
        return ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environmentId)
                .stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .filter(rule -> rule.getTargetHost() != null && !rule.getTargetHost().isBlank())
                .map(rule -> new AgentHttpRule(
                        rule.getId(), rule.getName(), rule.getTargetHost(), rule.getPath(),
                        rule.getMethod(),
                        jsonSupport.readStringMap(rule.getMatchHeaders()),
                        jsonSupport.readStringMap(rule.getMatchQuery()),
                        rule.getBodyMatchType(), rule.getBodyMatchValue(),
                        bodyConditions(rule.getMatchBody()), rule.getPriority()))
                .toList();
    }

    @Transactional
    public HttpMockRule create(Long projectId, HttpRuleRequest request) {
        return create(projectId, request, false, null);
    }

    @Transactional
    public HttpMockRule create(Long projectId, HttpRuleRequest request, boolean skipConflict, String summary) {
        return createInternal(projectId, request, skipConflict, summary, ActivityService.ACTION_CREATED);
    }

    /**
     * Copies a rule's full configuration into a new rule. The copy is disabled unless the
     * caller explicitly asks for it (and never enabled in a production environment), and the
     * method/path/target conflict check is skipped because duplicating a rule is the point.
     */
    @Transactional
    public HttpMockRule clone(Long ruleId, HttpRuleCloneRequest request) {
        HttpMockRule source = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        Long projectId = source.getProjectId();
        Long environmentId = request.environmentId() == null
                ? source.getEnvironmentId()
                : projectService.requireProjectEnvironment(projectId, request.environmentId()).getId();
        Environment targetEnvironment = projectService.requireProjectEnvironment(projectId, environmentId);
        // A clone defaults to disabled; callers that copy a whole environment can preserve the
        // source state by passing it explicitly.
        boolean enabled = request.enabled() != null && request.enabled();
        if (targetEnvironment.isProduction()) {
            enabled = false;
        }
        Instant now = Instant.now();
        Instant expiresAt = source.getExpiresAt();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            // An expired source must not produce an already-dead copy.
            expiresAt = now.plusSeconds(DEFAULT_TTL_SECONDS);
        }
        String name = request.name() == null || request.name().isBlank()
                ? copyName(source.getName())
                : truncate(request.name().trim(), 128);
        HttpRuleRequest base = toRequest(source);
        String path = request.path() == null || request.path().isBlank()
                ? base.path()
                : truncate(request.path().trim(), 512);
        HttpRuleRequest copy = new HttpRuleRequest(
                name, path, base.method(), base.matchHeaders(), base.matchQuery(),
                base.bodyMatchType(), base.bodyMatchValue(), base.statusCode(), base.contentType(),
                base.responseBody(), base.responseHeaders(), base.delayMs(), base.priority(),
                enabled, environmentId, expiresAt, expiresAt == null, base.sourceIps(), base.targetHost(),
                base.matchBody());
        return createInternal(projectId, copy, true,
                "复制 HTTP 规则「" + source.getName() + "」", ActivityService.ACTION_CREATED);
    }

    /** Clones a rule preserving its enabled state (used when cloning a whole environment). */
    @Transactional
    public HttpMockRule clonePreservingState(Long ruleId, Long environmentId) {
        HttpMockRule source = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        return clone(ruleId, new HttpRuleCloneRequest(null, source.isEnabled(), environmentId));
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
        if (enabled) {
            // Re-enabling a rule that already lives in a production environment is blocked too,
            // otherwise a rule created before the environment became production could be revived.
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(rule.getProjectId(), rule.getEnvironmentId()));
        }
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
        rule.setTargetHost(normalizeTargetHost(request.targetHost()));
        rule.setMethod(method);
        rule.setMatchHeaders(toJson(request.matchHeaders()));
        rule.setMatchQuery(toJson(request.matchQuery()));
        rule.setSourceIps(IpMatcher.normalize(request.sourceIps()));
        applyBodyMatch(rule, request);
        applyMatchBody(rule, request);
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
        // New rules are always rejected in production; updating an existing rule is still
        // allowed so it can be disabled, but it may not remain enabled there.
        if (rule.getId() == null || rule.isEnabled()) {
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(projectId, environmentId));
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
                // Server-side and outbound rules may legitimately share method+path; they apply
                // to different requests. Only the same target service is a real conflict.
                .filter(other -> Objects.equals(candidate.getTargetHost(), other.getTargetHost()))
                .filter(other -> !actor.equals(ownerOf(other)))
                .map(other -> {
                    Map<String, Object> conflict = new LinkedHashMap<>();
                    conflict.put("ruleId", other.getId());
                    conflict.put("ruleName", other.getName());
                    conflict.put("owner", ownerOf(other));
                    conflict.put("method", other.getMethod());
                    conflict.put("path", other.getPath());
                    conflict.put("targetHost", other.getTargetHost());
                    conflict.put("enabled", other.isEnabled());
                    conflict.put("expiresAt", other.getExpiresAt());
                    return conflict;
                })
                .toList();
        if (!conflicts.isEmpty()) {
            throw new ConflictException(
                    "同一环境下已存在他人创建的相同方法+路径+目标服务规则，请确认是否仍然创建", conflicts);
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
                rule.getExpiresAt() == null, rule.getSourceIps(), rule.getTargetHost(),
                bodyConditions(rule.getMatchBody()));
    }

    private void applyMatchBody(HttpMockRule rule, HttpRuleRequest request) {
        List<BodyCondition> conditions;
        try {
            conditions = BodyConditionMatcher.normalize(request.matchBody());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("matchBody: " + e.getMessage());
        }
        rule.setMatchBody(conditions.isEmpty() ? null : jsonSupport.write(conditions));
    }

    /** Stored text -> typed conditions; malformed legacy/manual rows never break rule listing. */
    private List<BodyCondition> bodyConditions(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return jsonSupport.readList(json, BodyCondition.class);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
    }

    /**
     * Normalizes a target service to {@code host[:port]} (lower case). Accepts every common
     * target service host, including an optional leading {@code *.} wildcard for subdomains.
     * Rejects schemes, paths, whitespace and lists so an outbound request can never be matched
     * by a value the agent cannot interpret.
     */
    public static String normalizeTargetHost(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (normalized.length() > MAX_TARGET_HOST_LENGTH) {
            throw new IllegalArgumentException(
                    "targetHost must be at most " + MAX_TARGET_HOST_LENGTH + " characters");
        }
        if (normalized.startsWith("[")) {
            return normalizeIpv6Target(normalized);
        }
        if (!TARGET_HOST_PATTERN.matcher(normalized).matches()) {
            throw new IllegalArgumentException(
                    "targetHost must be host, host:port, *.suffix or a bracketed IPv6 literal, "
                            + "e.g. api.example.com, api.example.com:8443, [::1], [::1]:8080");
        }
        int colon = normalized.lastIndexOf(':');
        if (colon >= 0) {
            requireValidPort(normalized.substring(colon + 1));
        }
        return normalized;
    }

    private static String normalizeIpv6Target(String normalized) {
        java.util.regex.Matcher matcher = TARGET_HOST_IPV6_PATTERN.matcher(normalized);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    "targetHost IPv6 literal must use brackets and an optional port, "
                            + "e.g. [::1] or [::1]:8080");
        }
        String literal = matcher.group(1);
        if (!literal.contains(":")) {
            throw new IllegalArgumentException("targetHost IPv6 literal is missing ':'");
        }
        try {
            java.net.InetAddress.getByName(literal);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalArgumentException("targetHost is not a valid IPv6 literal: " + literal);
        }
        String port = matcher.group(2);
        if (port != null) {
            requireValidPort(port);
        }
        return normalized;
    }

    private static void requireValidPort(String value) {
        int port;
        try {
            port = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("targetHost port must be a number between 1 and 65535");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("targetHost port must be between 1 and 65535");
        }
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

    private String copyName(String sourceName) {
        String base = sourceName == null || sourceName.isBlank() ? "HTTP 规则" : sourceName.trim();
        return truncate(base, 128 - 4) + "（副本）";
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private String toJson(Map<String, String> map) {
        return (map == null || map.isEmpty()) ? null : jsonSupport.write(map);
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
