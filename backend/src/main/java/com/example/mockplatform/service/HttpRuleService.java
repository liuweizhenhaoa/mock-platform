package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentHttpRule;
import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleCloneRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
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
    /** 责任人字段上限，与 {@code mock_http_rules.rule_owner} 列宽一致。 */
    public static final int MAX_OWNER_LENGTH = 64;
    private static final long DEFAULT_TTL_SECONDS = 24L * 3600;

    private static final Set<String> ALLOWED_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "ANY");
    private static final Set<String> BODY_MATCH_TYPES = Set.of("NONE", "EXACT", "CONTAINS", "JSON");
    private static final int MAX_BODY_MATCH_VALUE = 1024 * 1024;
    /** Hard ceiling for a single response body; larger saves are rejected with 413. */
    private static final int MAX_RESPONSE_BODY_BYTES = 10 * 1024 * 1024;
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
                        bodyConditions(rule.getMatchBody()),
                        matchConditions(rule.getMatchConditions()), rule.getPriority()))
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
                base.matchBody(), base.responseSequence(), base.matchConditions(),
                base.faultInjection());
        HttpMockRule created = createInternal(projectId, copy, true,
                "复制 HTTP 规则「" + source.getName() + "」", ActivityService.ACTION_CREATED);
        // 责任人属于治理信息，副本默认沿用来源规则的责任人，便于到期提醒仍能找到人。
        if (source.getOwner() != null) {
            created.setOwner(source.getOwner());
            ruleRepository.save(created);
        }
        return created;
    }

    /**
     * 设置 / 清除规则责任人（R31）。只改治理字段：不影响匹配、不写版本快照，只在活动日志留痕；
     * 值未变化时不产生活动记录（幂等）。空串或 null 表示清除显式责任人。
     */
    @Transactional
    public HttpMockRule setOwner(Long ruleId, String owner) {
        HttpMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("HTTP rule " + ruleId + " not found"));
        String normalized = normalizeOwner(owner);
        if (Objects.equals(rule.getOwner(), normalized)) {
            return rule;
        }
        String previous = rule.getOwner();
        rule.setOwner(normalized);
        ruleRepository.save(rule);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("previousOwner", previous);
        detail.put("owner", normalized);
        activityService.record(rule.getProjectId(), rule.getEnvironmentId(), ActivityService.ACTION_UPDATED,
                RESOURCE_TYPE, rule.getId(), rule.getName(),
                normalized == null
                        ? "清除 HTTP 规则「" + rule.getName() + "」的责任人"
                        : "设置 HTTP 规则「" + rule.getName() + "」的责任人为 " + normalized,
                detail);
        return rule;
    }

    /** 责任人归一化：去首尾空白、空串转 null、超长拒绝（400）。 */
    public static String normalizeOwner(String owner) {
        if (owner == null) {
            return null;
        }
        String trimmed = owner.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_OWNER_LENGTH) {
            throw new IllegalArgumentException("责任人最多 " + MAX_OWNER_LENGTH + " 个字符");
        }
        return trimmed;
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
        // Root-level catch-all paths (/, /*, /**, /{id}) are rejected for every write path.
        String path = HttpPathPolicy.normalizeRulePath(request.path());
        rule.setName(request.name());
        rule.setPath(path);
        rule.setTargetHost(normalizeTargetHost(request.targetHost()));
        rule.setMethod(method);
        rule.setMatchHeaders(toJson(request.matchHeaders()));
        rule.setMatchQuery(toJson(request.matchQuery()));
        rule.setSourceIps(IpMatcher.normalize(request.sourceIps()));
        applyBodyMatch(rule, request);
        applyMatchBody(rule, request);
        applyMatchConditions(rule, request);
        rule.setStatusCode(request.statusCode() == null ? 200 : request.statusCode());
        rule.setContentType(isBlank(request.contentType()) ? "application/json" : request.contentType());
        String responseBody = request.responseBody() == null ? "" : request.responseBody();
        if (responseBody.getBytes(StandardCharsets.UTF_8).length > MAX_RESPONSE_BODY_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE,
                    "响应体超过 10MB 上限，请精简后再保存");
        }
        rule.setResponseBody(responseBody);
        rule.setResponseHeaders(ResponseHeaderPolicy.validateAndSanitize(request.responseHeaders()));
        rule.setDelayMs(request.delayMs() == null ? 0 : request.delayMs());
        FaultInjection faultInjection = FaultInjectionSupport.normalize(request.faultInjection());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        rule.setEnabled(request.enabled() == null || request.enabled());
        ResponseSequence responseSequence = ResponseSequenceSupport.normalize(request.responseSequence());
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
        if (responseSequence != null) {
            // Production is read-only for mock behaviour, including stateful responses. Clearing
            // a sequence (null) stays possible so a production rule can be cleaned up.
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(projectId, environmentId),
                    "配置响应序列");
        }
        if (faultInjection != null) {
            // Same guard shape as the sequence: an enabled fault must never be saved against a
            // production environment, while clearing it (null) stays possible for cleanup.
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(projectId, environmentId),
                    "配置故障注入");
        }
        rule.setEnvironmentId(environmentId);
        rule.setResponseSequence(responseSequence);
        rule.setFaultInjection(faultInjection);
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

    /**
     * Dry-run validation for the batch wizard: runs the exact same normalization, path policy,
     * condition validation and production guard as a real create, without saving anything.
     */
    HttpMockRule prepareCandidate(Long projectId, HttpRuleRequest request) {
        projectService.get(projectId);
        HttpMockRule rule = new HttpMockRule();
        rule.setProjectId(projectId);
        apply(rule, projectId, request, null);
        return rule;
    }

    /**
     * A conflict is reported only when another user's rule in the same environment has exactly
     * the same matching conditions: method, path, target service, header conditions, query
     * conditions, body conditions and priority. Sharing only method+path is not enough — a
     * scenario rule and the base rule legitimately live on the same path and are separated by
     * their headers. The payload lists both rules' conditions (and any differences) so the UI
     * can explain what would be duplicated before the caller confirms with force=true.
     */
    private void requireNoConflict(HttpMockRule candidate, Long ignoreId) {
        List<Map<String, Object>> conflicts = conflictingRules(candidate, ignoreId,
                ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        candidate.getProjectId(), candidate.getEnvironmentId()),
                false);
        if (!conflicts.isEmpty()) {
            throw new ConflictException(
                    "同一环境下已存在条件完全相同的规则（方法+路径+目标服务+请求头/查询/请求体+优先级），"
                            + "请确认是否仍然创建", conflicts);
        }
    }

    /** Shared exact-duplicate detector used by both single writes and the batch service. */
    List<Map<String, Object>> conflictingRules(HttpMockRule candidate, Long ignoreId,
                                               Iterable<HttpMockRule> pool,
                                               boolean includeSameOwner) {
        String actor = AuditSupport.currentActor();
        List<Map<String, Object>> conflicts = new java.util.ArrayList<>();
        for (HttpMockRule other : pool) {
            if (Objects.equals(other.getId(), ignoreId)) {
                continue;
            }
            if (!sameRuleIdentity(candidate, other)) {
                continue;
            }
            if (!includeSameOwner && actor.equals(ownerOf(other))) {
                continue;
            }
            conflicts.add(conflictEntry(candidate, other));
        }
        return conflicts;
    }

    boolean sameRuleIdentity(HttpMockRule candidate, HttpMockRule other) {
        if (candidate == null || other == null) {
            return false;
        }
        if (!Objects.equals(candidate.getProjectId(), other.getProjectId())) {
            return false;
        }
        if (!Objects.equals(candidate.getEnvironmentId(), other.getEnvironmentId())) {
            return false;
        }
        return candidate.getMethod().equals(other.getMethod())
                && candidate.getPath().equals(other.getPath())
                && Objects.equals(candidate.getTargetHost(), other.getTargetHost())
                && sameMatchConditions(candidate, other);
    }

    Map<String, Object> conflictEntry(HttpMockRule candidate, HttpMockRule other) {
        Map<String, Object> conflict = new LinkedHashMap<>();
        conflict.put("ruleId", other.getId());
        conflict.put("ruleName", other.getName());
        conflict.put("owner", ownerOf(other));
        conflict.put("method", other.getMethod());
        conflict.put("path", other.getPath());
        conflict.put("targetHost", other.getTargetHost());
        conflict.put("priority", other.getPriority());
        conflict.put("enabled", other.isEnabled());
        conflict.put("expiresAt", other.getExpiresAt());
        conflict.put("conditions", conditionsOf(other));
        conflict.put("candidateConditions", conditionsOf(candidate));
        conflict.put("differences", differencesOf(candidate, other));
        return conflict;
    }

    /** Exact equivalence of every matching condition plus priority; request bodies compared by JSON value. */
    boolean sameMatchConditions(HttpMockRule left, HttpMockRule right) {
        return left.getPriority() == right.getPriority()
                && Objects.equals(normalizedBodyType(left), normalizedBodyType(right))
                && sameBodyValue(left, right)
                && canonicalMap(left.getMatchHeaders(), true)
                        .equals(canonicalMap(right.getMatchHeaders(), true))
                && canonicalMap(left.getMatchQuery(), false)
                        .equals(canonicalMap(right.getMatchQuery(), false))
                && Objects.equals(canonicalJson(left.getMatchBody()), canonicalJson(right.getMatchBody()))
                && Objects.equals(canonicalJson(left.getMatchConditions()),
                        canonicalJson(right.getMatchConditions()));
    }

    /** JSON bodies are compared as trees so field order and whitespace do not create a conflict. */
    private boolean sameBodyValue(HttpMockRule left, HttpMockRule right) {
        if ("JSON".equals(normalizedBodyType(left)) && "JSON".equals(normalizedBodyType(right))) {
            return Objects.equals(canonicalJson(left.getBodyMatchValue()),
                    canonicalJson(right.getBodyMatchValue()));
        }
        return Objects.equals(left.getBodyMatchValue(), right.getBodyMatchValue());
    }

    private List<Map<String, Object>> differencesOf(HttpMockRule candidate, HttpMockRule other) {
        List<Map<String, Object>> differences = new java.util.ArrayList<>();
        addDifference(differences, "priority", candidate.getPriority(), other.getPriority());
        addDifference(differences, "matchHeaders",
                canonicalMap(candidate.getMatchHeaders(), true),
                canonicalMap(other.getMatchHeaders(), true));
        addDifference(differences, "matchQuery",
                canonicalMap(candidate.getMatchQuery(), false),
                canonicalMap(other.getMatchQuery(), false));
        addDifference(differences, "bodyMatchType",
                normalizedBodyType(candidate), normalizedBodyType(other));
        addDifference(differences, "bodyMatchValue",
                candidate.getBodyMatchValue(), other.getBodyMatchValue());
        addDifference(differences, "matchBody",
                canonicalJson(candidate.getMatchBody()), canonicalJson(other.getMatchBody()));
        addDifference(differences, "matchConditions",
                canonicalJson(candidate.getMatchConditions()),
                canonicalJson(other.getMatchConditions()));
        return differences;
    }

    private void addDifference(List<Map<String, Object>> differences, String field,
                               Object candidateValue, Object existingValue) {
        if (Objects.equals(candidateValue, existingValue)) {
            return;
        }
        Map<String, Object> difference = new LinkedHashMap<>();
        difference.put("field", field);
        difference.put("candidateValue", candidateValue);
        difference.put("existingValue", existingValue);
        differences.add(difference);
    }

    Map<String, Object> conditionsOf(HttpMockRule rule) {
        Map<String, Object> conditions = new LinkedHashMap<>();
        conditions.put("method", rule.getMethod());
        conditions.put("path", rule.getPath());
        conditions.put("targetHost", rule.getTargetHost());
        conditions.put("priority", rule.getPriority());
        conditions.put("matchHeaders", canonicalMap(rule.getMatchHeaders(), true));
        conditions.put("matchQuery", canonicalMap(rule.getMatchQuery(), false));
        conditions.put("bodyMatchType", normalizedBodyType(rule));
        conditions.put("bodyMatchValue", rule.getBodyMatchValue());
        conditions.put("matchBody", canonicalJson(rule.getMatchBody()));
        conditions.put("matchConditions", canonicalJson(rule.getMatchConditions()));
        return conditions;
    }

    private String normalizedBodyType(HttpMockRule rule) {
        String type = rule.getBodyMatchType();
        return type == null || type.isBlank() ? "NONE" : type.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * Header names are case-insensitive and header/query values match case-insensitively, so the
     * comparison key folds both. Query names stay case-sensitive because the servlet exposes them
     * verbatim.
     */
    private Map<String, String> canonicalMap(String json, boolean lowerCaseKeys) {
        Map<String, String> sorted = new java.util.TreeMap<>();
        for (Map.Entry<String, String> entry : jsonSupport.readStringMap(json).entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim();
            if (lowerCaseKeys) {
                key = key.toLowerCase(Locale.ROOT);
            }
            String value = entry.getValue() == null ? null : entry.getValue().trim().toLowerCase(Locale.ROOT);
            sorted.put(key, value);
        }
        return sorted;
    }

    private Object canonicalJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        var node = jsonSupport.readTreeStrictOrNull(json);
        return node == null ? json : node;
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

    String ownerOf(HttpMockRule rule) {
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
                bodyConditions(rule.getMatchBody()), rule.getResponseSequence(),
                matchConditions(rule.getMatchConditions()), rule.getFaultInjection());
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

    private void applyMatchConditions(HttpMockRule rule, HttpRuleRequest request) {
        List<MatchCondition> conditions;
        try {
            conditions = MatchConditionMatcher.normalize(request.matchConditions());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("matchConditions: " + e.getMessage());
        }
        rule.setMatchConditions(conditions.isEmpty() ? null : jsonSupport.write(conditions));
    }

    /** Stored text -> typed conditions; malformed legacy/manual rows never break rule listing. */
    private List<MatchCondition> matchConditions(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return jsonSupport.readList(json, MatchCondition.class);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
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
