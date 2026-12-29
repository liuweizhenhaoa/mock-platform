package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.BatchConditionsRequest;
import com.example.mockplatform.dto.BatchCreateResult;
import com.example.mockplatform.dto.BatchResponseRequest;
import com.example.mockplatform.dto.BatchRulePreviewRequest;
import com.example.mockplatform.dto.BatchRulePreviewResponse;
import com.example.mockplatform.dto.BatchUndoPreviewResponse;
import com.example.mockplatform.dto.BatchUndoRequest;
import com.example.mockplatform.dto.BatchUndoResult;
import com.example.mockplatform.dto.BatchUpdateResult;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.entity.BatchUndoLedger;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.BatchUndoLedgerRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Batch Mock wizard backend: dry-run preview, atomic batch create and atomic batch updates of
 * conditions / responses.
 *
 * <p>Writes run inside a single transaction: one validation or conflict failure rolls the whole
 * batch back, so no half-finished set of rules is ever left behind. Idempotency keys are kept in
 * a bounded in-memory cache (no new table) and replay the exact same result for 10 minutes.
 * The rollback ledger is durable (mock_batch_undo_ledger): the pre-batch snapshots commit with
 * the batch itself and survive restarts, trimmed to the newest {@link #UNDO_LIMIT} batches.</p>
 */
@Service
public class HttpRuleBatchService {

    private static final String DEFAULT_RESPONSE_BODY = "{\"code\":0,\"message\":\"ok\",\"data\":{}}";
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_BATCH_RULES = 200;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 200;
    private static final Duration IDEMPOTENCY_TTL = Duration.ofMinutes(10);

    private final HttpRuleService ruleService;
    private final HttpMockRuleRepository ruleRepository;
    private final BatchUndoLedgerRepository ledgerRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final TransactionTemplate transaction;
    private final Map<String, CachedBatch> idempotencyCache = new ConcurrentHashMap<>();
    private final Object idempotencyMonitor = new Object();

    /** 批量回滚台账：落库保留最近 UNDO_LIMIT 个「已应用」批次的改前快照（重启后仍可回滚）。 */
    private static final int UNDO_LIMIT = 20;
    private static final TypeReference<LinkedHashMap<Long, HttpRuleRequest>> UNDO_PAYLOAD =
            new TypeReference<>() {
            };

    private record UndoEntry(String batchId, Long projectId, String scope,
                             Map<Long, HttpRuleRequest> before, Instant createdAt) {
    }

    private record CachedBatch(String fingerprint, List<HttpMockRule> rules, boolean mixedResponses,
                               Instant expiresAt) {
    }

    public HttpRuleBatchService(HttpRuleService ruleService,
                                HttpMockRuleRepository ruleRepository,
                                BatchUndoLedgerRepository ledgerRepository,
                                ProjectService projectService,
                                JsonSupport jsonSupport,
                                PlatformTransactionManager transactionManager) {
        this.ruleService = ruleService;
        this.ruleRepository = ruleRepository;
        this.ledgerRepository = ledgerRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ preview

    public BatchRulePreviewResponse preview(Long projectId, BatchRulePreviewRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量预检请求体不能为空");
        }
        Environment environment = resolveEnvironment(projectId, request.environmentId());
        // Preview is part of the write path: production rejects it just like create/update.
        ProductionGuard.requireMockAllowed(environment, "批量 Mock 预检");
        List<String> warnings = new ArrayList<>();
        List<HttpRuleRequest> built = buildRules(projectId, environment, request, warnings);
        if (built.size() > MAX_BATCH_RULES) {
            throw new IllegalArgumentException("一次最多批量生成 " + MAX_BATCH_RULES + " 条规则");
        }
        List<HttpMockRule> candidates = new ArrayList<>();
        for (HttpRuleRequest ruleRequest : built) {
            HttpMockRule candidate = ruleService.prepareCandidate(projectId, ruleRequest);
            validateCandidate(candidate);
            candidates.add(candidate);
        }
        List<HttpMockRule> existing = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId());
        List<Map<String, Object>> conflicts = collectConflicts(candidates, existing);
        List<Map<String, Object>> overlaps = collectOverlaps(candidates, existing);
        List<HttpRuleRequest> normalized = candidates.stream().map(ruleService::snapshotOf).toList();
        return new BatchRulePreviewResponse(normalized.size(), environment.getId(), environment.getCode(),
                normalized, conflicts, overlaps, List.copyOf(new LinkedHashSet<>(warnings)));
    }

    private List<HttpRuleRequest> buildRules(Long projectId, Environment environment,
                                             BatchRulePreviewRequest request, List<String> warnings) {
        String method = normalizeMethod(request.method());
        List<MatchCondition> conditions = normalizeBatchConditions(request.conditions());
        int priority = request.priority() == null ? 0 : request.priority();
        boolean enabled = request.enabled() == null || request.enabled();
        Instant expiresAt = request.expiresAt();
        Boolean requestedPermanent = request.permanent();
        boolean permanent = expiresAt == null
                && !Boolean.FALSE.equals(requestedPermanent);
        BatchRulePreviewRequest.Range range = request.range();
        String rangeType = range == null || range.type() == null || range.type().isBlank()
                ? "prefix" : range.type().trim().toLowerCase(Locale.ROOT);
        if ("prefix".equals(rangeType)) {
            String prefix = HttpPathPolicy.normalizePrefix(range == null ? null : range.pathPrefix());
            String path = HttpPathPolicy.wildcardPath(prefix);
            if (prefix.length() > 1 && prefix.substring(1).split("/").length == 1) {
                warnings.add("前缀 " + prefix + " 比较宽，会覆盖该前缀下所有接口；如只想 Mock 某组接口建议再细分一层。");
            }
            String name = cleanName(request.name());
            if (name == null) {
                name = truncate(prefix + " 前缀 Mock", MAX_NAME_LENGTH);
            }
            BatchRulePreviewRequest.ResponseSpec response = request.response();
            HttpRuleRequest rule = new HttpRuleRequest(
                    name, path, method, null, null, "NONE", null,
                    response != null && response.statusCode() != null ? response.statusCode() : 200,
                    firstNonBlank(response == null ? null : response.contentType(), "application/json"),
                    response != null && response.responseBody() != null
                            ? response.responseBody() : DEFAULT_RESPONSE_BODY,
                    response == null ? null : response.responseHeaders(),
                    response != null && response.delayMs() != null ? response.delayMs() : 0,
                    priority, enabled, environment.getId(), expiresAt, permanent,
                    null, null, null, null, conditions,
                    response == null ? null : response.faultInjection());
            return List.of(rule);
        }
        if ("interfaces".equals(rangeType) || "interface".equals(rangeType)) {
            List<BatchRulePreviewRequest.InterfaceSpec> specs = range.interfaces();
            if (specs == null || specs.isEmpty()) {
                throw new IllegalArgumentException("请至少勾选 1 个接口");
            }
            Set<String> seen = new LinkedHashSet<>();
            List<HttpRuleRequest> rules = new ArrayList<>();
            int skipped = 0;
            for (BatchRulePreviewRequest.InterfaceSpec spec : specs) {
                if (spec == null) {
                    continue;
                }
                String specPath = HttpPathPolicy.normalizeRulePath(spec.path());
                String specMethod = normalizeMethod(spec.method() == null ? method : spec.method());
                String key = specMethod + " " + specPath;
                if (!seen.add(key)) {
                    skipped++;
                    continue;
                }
                String name = cleanName(spec.name());
                if (name == null) {
                    name = defaultExactName(specMethod, specPath);
                }
                BatchRulePreviewRequest.ResponseSpec shared = request.response();
                Integer statusCode = spec.statusCode() != null
                        ? spec.statusCode()
                        : (shared != null && shared.statusCode() != null ? shared.statusCode() : 200);
                String contentType = firstNonBlank(spec.contentType(),
                        shared == null ? null : shared.contentType(), "application/json");
                String responseBody;
                if (spec.responseBody() != null) {
                    responseBody = spec.responseBody();
                } else if (shared != null && shared.responseBody() != null) {
                    responseBody = shared.responseBody();
                } else {
                    responseBody = DEFAULT_RESPONSE_BODY;
                }
                Map<String, List<String>> responseHeaders = spec.responseHeaders() != null
                        ? spec.responseHeaders()
                        : (shared == null ? null : shared.responseHeaders());
                Integer delayMs = spec.delayMs() != null
                        ? spec.delayMs()
                        : (shared != null && shared.delayMs() != null ? shared.delayMs() : 0);
                FaultInjection fault = spec.faultInjection() != null
                        ? spec.faultInjection()
                        : (shared == null ? null : shared.faultInjection());
                rules.add(new HttpRuleRequest(
                        name, specPath, specMethod, null, null, "NONE", null,
                        statusCode, contentType, responseBody, responseHeaders, delayMs,
                        priority, enabled, environment.getId(), expiresAt, permanent,
                        null, spec.targetHost(), null, null, conditions, fault));
            }
            if (skipped > 0) {
                warnings.add("已按 方法+路径 去重 " + skipped + " 个重复接口");
            }
            if (rules.isEmpty()) {
                throw new IllegalArgumentException("请至少勾选 1 个接口");
            }
            return rules;
        }
        throw new IllegalArgumentException("不支持的生成方式：" + rangeType + "（仅支持 prefix / interfaces）");
    }

    private List<MatchCondition> normalizeBatchConditions(List<MatchCondition> input) {
        try {
            return MatchConditionMatcher.normalize(input);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("统一条件不合法：" + e.getMessage());
        }
    }

    private List<Map<String, Object>> collectConflicts(List<HttpMockRule> candidates,
                                                       List<HttpMockRule> existing) {
        List<Map<String, Object>> conflicts = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            HttpMockRule candidate = candidates.get(i);
            for (HttpMockRule other : existing) {
                if (ruleService.sameRuleIdentity(candidate, other)) {
                    conflicts.add(conflictMap(i, candidate, other, "existing"));
                }
            }
            for (int j = 0; j < i; j++) {
                HttpMockRule earlier = candidates.get(j);
                if (ruleService.sameRuleIdentity(candidate, earlier)) {
                    Map<String, Object> conflict = conflictMap(i, candidate, earlier, "batch-duplicate");
                    conflict.put("ruleId", null);
                    conflict.put("ruleName", "本批次第 " + (j + 1) + " 条");
                    conflict.put("owner", "batch");
                    conflicts.add(conflict);
                }
            }
        }
        return conflicts;
    }

    private Map<String, Object> conflictMap(int index, HttpMockRule candidate, HttpMockRule existing,
                                            String reason) {
        Map<String, Object> conflict = new LinkedHashMap<>();
        conflict.put("candidateIndex", index);
        conflict.put("candidateName", candidate.getName());
        conflict.put("candidateMethod", candidate.getMethod());
        conflict.put("candidatePath", candidate.getPath());
        conflict.put("candidateConditions", ruleService.conditionsOf(candidate));
        conflict.put("reason", reason);
        conflict.put("ruleId", existing.getId());
        conflict.put("ruleName", existing.getName());
        conflict.put("owner", ruleService.ownerOf(existing));
        conflict.put("method", existing.getMethod());
        conflict.put("path", existing.getPath());
        conflict.put("targetHost", existing.getTargetHost());
        conflict.put("priority", existing.getPriority());
        conflict.put("enabled", existing.isEnabled());
        conflict.put("expiresAt", existing.getExpiresAt());
        conflict.put("conditions", ruleService.conditionsOf(existing));
        return conflict;
    }

    private List<Map<String, Object>> collectOverlaps(List<HttpMockRule> candidates,
                                                      List<HttpMockRule> existing) {
        Map<String, Map<String, Object>> overlaps = new LinkedHashMap<>();
        for (HttpMockRule candidate : candidates) {
            for (HttpMockRule other : existing) {
                if (!Objects.equals(candidate.getTargetHost(), other.getTargetHost())) {
                    continue;
                }
                if (!methodMatches(candidate.getMethod(), other.getMethod())) {
                    continue;
                }
                if (!pathPatternsOverlap(candidate.getPath(), other.getPath())) {
                    continue;
                }
                Map<String, Object> overlap = new LinkedHashMap<>();
                overlap.put("ruleId", other.getId());
                overlap.put("name", other.getName());
                overlap.put("method", other.getMethod());
                overlap.put("path", other.getPath());
                overlap.put("priority", other.getPriority());
                overlap.put("enabled", other.isEnabled());
                overlaps.putIfAbsent("rule-" + other.getId(), overlap);
            }
        }
        return new ArrayList<>(overlaps.values());
    }

    // ------------------------------------------------------------------ batch create

    public BatchCreateResult createBatch(Long projectId, List<HttpRuleRequest> requests,
                                         boolean force, String idempotencyKey) {
        projectService.get(projectId);
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("批量创建至少需要 1 条规则");
        }
        if (requests.size() > MAX_BATCH_RULES) {
            throw new IllegalArgumentException("一次最多批量创建 " + MAX_BATCH_RULES + " 条规则");
        }
        String key = normalizeIdempotencyKey(idempotencyKey);
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("rules", requests);
        fp.put("force", force);
        String fingerprint = jsonSupport.write(fp);
        synchronized (idempotencyMonitor) {
            if (key != null) {
                CachedBatch cached = liveCache(cacheKey(projectId, "create", key));
                if (cached != null) {
                    if (!cached.fingerprint().equals(fingerprint)) {
                        throw new IllegalArgumentException("幂等键已用于不同的批量请求，请更换 idempotencyKey");
                    }
                    return new BatchCreateResult(cached.rules().size(), cached.rules(), true);
                }
            }
            BatchCreateResult result = transaction.execute(status ->
                    doCreateBatch(projectId, requests, force));
            if (result == null) {
                throw new IllegalStateException("批量创建未返回结果");
            }
            if (key != null) {
                storeCache(cacheKey(projectId, "create", key), new CachedBatch(
                        fingerprint, result.created(), false, Instant.now().plus(IDEMPOTENCY_TTL)));
            }
            return result;
        }
    }

    private BatchCreateResult doCreateBatch(Long projectId, List<HttpRuleRequest> requests,
                                            boolean force) {
        List<HttpMockRule> candidates = new ArrayList<>();
        for (HttpRuleRequest request : requests) {
            if (request == null) {
                throw new IllegalArgumentException("批量规则列表中存在空项");
            }
            Environment environment = resolveEnvironment(projectId, request.environmentId());
            // Reject production even when a rule is disabled: the batch endpoint is write-only
            // for non-production environments.
            ProductionGuard.requireMockAllowed(environment, "批量 Mock 创建");
            HttpRuleRequest normalized = withEnvironment(request, environment.getId());
            HttpMockRule candidate = ruleService.prepareCandidate(projectId, normalized);
            validateCandidate(candidate);
            candidates.add(candidate);
        }
        if (!force) {
            List<Map<String, Object>> conflicts = new ArrayList<>();
            Map<Long, List<HttpMockRule>> existingByEnv = new LinkedHashMap<>();
            for (int i = 0; i < candidates.size(); i++) {
                HttpMockRule candidate = candidates.get(i);
                List<HttpMockRule> existing = existingByEnv.computeIfAbsent(candidate.getEnvironmentId(),
                        envId -> ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                                projectId, envId));
                for (HttpMockRule other : existing) {
                    if (ruleService.sameRuleIdentity(candidate, other)) {
                        conflicts.add(conflictMap(i, candidate, other, "existing"));
                    }
                }
                for (int j = 0; j < i; j++) {
                    HttpMockRule earlier = candidates.get(j);
                    if (ruleService.sameRuleIdentity(candidate, earlier)) {
                        Map<String, Object> conflict = conflictMap(i, candidate, earlier, "batch-duplicate");
                        conflict.put("ruleId", null);
                        conflict.put("ruleName", "本批次第 " + (j + 1) + " 条");
                        conflict.put("owner", "batch");
                        conflicts.add(conflict);
                    }
                }
            }
            if (!conflicts.isEmpty()) {
                throw new ConflictException(
                        "批量创建失败：本批次存在重复/冲突规则，未写入任何规则。请确认是否仍然创建", conflicts);
            }
        }
        List<HttpMockRule> created = new ArrayList<>();
        for (int i = 0; i < requests.size(); i++) {
            HttpRuleRequest request = withEnvironment(requests.get(i), candidates.get(i).getEnvironmentId());
            created.add(ruleService.create(projectId, request, true, "批量 Mock 创建"));
        }
        return new BatchCreateResult(created.size(), created, false);
    }

    // ------------------------------------------------------------------ batch conditions

    public BatchUpdateResult updateConditions(Long projectId, BatchConditionsRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量加条件请求体不能为空");
        }
        List<MatchCondition> additions;
        try {
            additions = MatchConditionMatcher.normalize(request.conditions());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("统一条件不合法：" + e.getMessage());
        }
        if (additions.isEmpty()) {
            throw new IllegalArgumentException("请至少添加 1 个条件");
        }
        List<HttpMockRule> rules = loadRulesForUpdate(projectId, request.ruleIds());
        List<HttpRuleRequest> proposed = new ArrayList<>();
        Map<Long, HttpRuleRequest> beforeSnapshots = new LinkedHashMap<>();
        for (HttpMockRule rule : rules) {
            HttpRuleRequest base = ruleService.snapshotOf(rule);
            beforeSnapshots.put(rule.getId(), base);
            List<MatchCondition> existing = base.matchConditions() == null
                    ? List.of() : base.matchConditions();
            List<MatchCondition> merged = new ArrayList<>(existing);
            merged.addAll(additions);
            try {
                MatchConditionMatcher.normalize(merged);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "规则「" + rule.getName() + "」合并条件后不合法：" + e.getMessage());
            }
            proposed.add(withConditions(base, merged));
        }
        List<Map<String, Object>> shadowed = shadowedRules(projectId, rules);
        boolean dryRun = Boolean.TRUE.equals(request.dryRun());
        if (dryRun) {
            return new BatchUpdateResult(rules.size(), rules, shadowed, true, false, false);
        }
        String key = normalizeIdempotencyKey(request.idempotencyKey());
        String fingerprint = conditionFingerprint(request.ruleIds(), additions);
        synchronized (idempotencyMonitor) {
            CachedBatch cached = key == null ? null : liveCache(cacheKey(projectId, "conditions", key));
            if (cached != null) {
                if (!cached.fingerprint().equals(fingerprint)) {
                    throw new IllegalArgumentException("幂等键已用于不同的批量请求，请更换 idempotencyKey");
                }
                return new BatchUpdateResult(cached.rules().size(), cached.rules(), shadowed,
                        false, false, true);
            }
            BatchUpdateResult result = transaction.execute(status -> {
                List<HttpMockRule> updated = new ArrayList<>();
                for (int i = 0; i < rules.size(); i++) {
                    updated.add(ruleService.update(rules.get(i).getId(), proposed.get(i), false,
                            "批量加条件"));
                }
                // 台账行与批量改动同事务提交：崩溃也不会留下「改了但记不了账」的批次。
                String batchId = UUID.randomUUID().toString();
                pushUndo(new UndoEntry(batchId, projectId, "CONDITIONS", beforeSnapshots, Instant.now()));
                return new BatchUpdateResult(updated.size(), updated, shadowed, false, false, false,
                        batchId);
            });
            if (result == null) {
                throw new IllegalStateException("批量加条件未返回结果");
            }
            if (key != null) {
                storeCache(cacheKey(projectId, "conditions", key), new CachedBatch(
                        fingerprint, result.rules(), false, Instant.now().plus(IDEMPOTENCY_TTL)));
            }
            return result;
        }
    }

    // ------------------------------------------------------------------ batch response

    public BatchUpdateResult updateResponse(Long projectId, BatchResponseRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量改响应请求体不能为空");
        }
        if (request.statusCode() == null || request.statusCode() < 100 || request.statusCode() > 599) {
            throw new IllegalArgumentException("状态码需在 100-599 之间");
        }
        if (request.responseBody() == null || request.responseBody().isBlank()) {
            throw new IllegalArgumentException("响应体不能为空");
        }
        String contentType = firstNonBlank(request.contentType(), "application/json");
        if (contentType.toLowerCase(Locale.ROOT).contains("json")) {
            try {
                jsonSupport.requireValidJson(request.responseBody(), "响应体");
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("响应体不是合法的 JSON：" + e.getMessage());
            }
        }
        List<HttpMockRule> rules = loadRulesForUpdate(projectId, request.ruleIds());
        boolean mixedResponses = isMixedResponse(rules);
        List<HttpRuleRequest> proposed = new ArrayList<>();
        Map<Long, HttpRuleRequest> beforeSnapshots = new LinkedHashMap<>();
        for (HttpMockRule rule : rules) {
            HttpRuleRequest base = ruleService.snapshotOf(rule);
            beforeSnapshots.put(rule.getId(), base);
            Integer delayMs = request.delayMs() != null ? request.delayMs() : base.delayMs();
            // Same "absent keeps the current value" rule as the delay, so a batch 改响应 never quietly
            // removes an intentional 超时/断连. mode=none normalises to null and clears it for all.
            FaultInjection fault = request.faultInjection() == null
                    ? base.faultInjection()
                    : FaultInjectionSupport.normalize(request.faultInjection());
            proposed.add(withResponse(base, request.statusCode(), contentType,
                    request.responseBody(),
                    request.responseHeaders() != null ? request.responseHeaders() : base.responseHeaders(),
                    delayMs, fault));
        }
        boolean dryRun = Boolean.TRUE.equals(request.dryRun());
        if (dryRun) {
            return new BatchUpdateResult(rules.size(), rules, List.of(), true, mixedResponses, false);
        }
        String key = normalizeIdempotencyKey(request.idempotencyKey());
        String fingerprint = responseFingerprint(request.ruleIds(), request.statusCode(), contentType,
                request.responseBody(), request.responseHeaders(), request.delayMs(),
                request.faultInjection());
        synchronized (idempotencyMonitor) {
            CachedBatch cached = key == null ? null : liveCache(cacheKey(projectId, "response", key));
            if (cached != null) {
                if (!cached.fingerprint().equals(fingerprint)) {
                    throw new IllegalArgumentException("幂等键已用于不同的批量请求，请更换 idempotencyKey");
                }
                return new BatchUpdateResult(cached.rules().size(), cached.rules(), List.of(),
                        false, cached.mixedResponses(), true);
            }
            BatchUpdateResult result = transaction.execute(status -> {
                List<HttpMockRule> updated = new ArrayList<>();
                for (int i = 0; i < rules.size(); i++) {
                    updated.add(ruleService.update(rules.get(i).getId(), proposed.get(i), false,
                            "批量改响应"));
                }
                String batchId = UUID.randomUUID().toString();
                pushUndo(new UndoEntry(batchId, projectId, "RESPONSE", beforeSnapshots, Instant.now()));
                return new BatchUpdateResult(updated.size(), updated, List.of(), false,
                        mixedResponses, false, batchId);
            });
            if (result == null) {
                throw new IllegalStateException("批量改响应未返回结果");
            }
            if (key != null) {
                storeCache(cacheKey(projectId, "response", key), new CachedBatch(
                        fingerprint, result.rules(), mixedResponses,
                        Instant.now().plus(IDEMPOTENCY_TTL)));
            }
            return result;
        }
    }

    private boolean isMixedResponse(List<HttpMockRule> rules) {
        if (rules.size() <= 1) {
            return false;
        }
        String first = null;
        for (HttpMockRule rule : rules) {
            // 故障注入也是「响应」的一部分：一批里有人配了超时、有人正常返回时，统一覆盖值得提醒。
            String signature = rule.getStatusCode() + "|" + rule.getContentType() + "|"
                    + (rule.getResponseBody() == null ? "" : rule.getResponseBody()) + "|"
                    + (rule.getFaultInjection() == null ? "none" : rule.getFaultInjection().mode());
            if (first == null) {
                first = signature;
            } else if (!first.equals(signature)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ batch undo (回滚)

    /** Read-only preview of 「回滚这批改动」: per-rule 改前/现在 摘要 + 范围内字段是否仍待还原. */
    public BatchUndoPreviewResponse undoPreview(Long projectId, String batchId) {
        synchronized (idempotencyMonitor) {
            UndoEntry entry = requireUndoEntry(projectId, batchId);
            List<BatchUndoPreviewResponse.Row> rows = new ArrayList<>();
            int restorable = 0;
            int already = 0;
            int missing = 0;
            for (Map.Entry<Long, HttpRuleRequest> item : entry.before().entrySet()) {
                HttpRuleRequest before = item.getValue();
                HttpMockRule rule = ruleRepository.findById(item.getKey()).orElse(null);
                if (rule == null) {
                    missing++;
                    rows.add(new BatchUndoPreviewResponse.Row(item.getKey(), before.name(),
                            "RULE_MISSING", summaryOf(entry.scope(), before), "（规则已删除，跳过）", List.of()));
                    continue;
                }
                HttpRuleRequest current = ruleService.snapshotOf(rule);
                List<String> drift = outOfScopeChanges(entry.scope(), before, current);
                if (scopeEquals(entry.scope(), before, current)) {
                    already++;
                    rows.add(new BatchUndoPreviewResponse.Row(item.getKey(), current.name(),
                            "ALREADY_RESTORED", summaryOf(entry.scope(), before),
                            summaryOf(entry.scope(), current), drift));
                } else {
                    restorable++;
                    rows.add(new BatchUndoPreviewResponse.Row(item.getKey(), current.name(),
                            "RESTORABLE", summaryOf(entry.scope(), before),
                            summaryOf(entry.scope(), current), drift));
                }
            }
            return new BatchUndoPreviewResponse(batchId, entry.scope(), restorable, already,
                    missing, rows);
        }
    }

    /**
     * Executes the rollback: restores only the fields inside the batch scope from the pre-batch
     * snapshot, keeps any later edits outside the scope, and consumes the ledger entry so the
     * same batch cannot be rolled back twice.
     */
    public BatchUndoResult undo(Long projectId, BatchUndoRequest request) {
        if (request == null || request.batchId() == null || request.batchId().isBlank()) {
            throw new IllegalArgumentException("请提供要回滚的批次号");
        }
        synchronized (idempotencyMonitor) {
            UndoEntry entry = requireUndoEntry(projectId, request.batchId());
            BatchUndoResult result = transaction.execute(status -> {
                List<HttpMockRule> restored = new ArrayList<>();
                int skippedMissing = 0;
                for (Map.Entry<Long, HttpRuleRequest> item : entry.before().entrySet()) {
                    HttpMockRule rule = ruleRepository.findById(item.getKey()).orElse(null);
                    if (rule == null) {
                        skippedMissing++;
                        continue;
                    }
                    HttpRuleRequest current = ruleService.snapshotOf(rule);
                    if (scopeEquals(entry.scope(), item.getValue(), current)) {
                        continue;
                    }
                    restored.add(ruleService.update(rule.getId(),
                            restoreScope(entry.scope(), current, item.getValue()), false, "批量回滚"));
                }
                // 台账行随回滚同事务消耗：同一批次不会被回滚两次，也不会「还原了但台账还在」。
                ledgerRepository.findByBatchId(entry.batchId()).ifPresent(ledgerRepository::delete);
                return new BatchUndoResult(entry.batchId(), entry.scope(), restored.size(),
                        skippedMissing, restored);
            });
            if (result == null) {
                throw new IllegalStateException("批量回滚未返回结果");
            }
            return result;
        }
    }

    private void pushUndo(UndoEntry entry) {
        BatchUndoLedger row = new BatchUndoLedger();
        row.setBatchId(entry.batchId());
        row.setProjectId(entry.projectId());
        row.setScope(entry.scope());
        row.setCreatedAt(entry.createdAt());
        row.setPayload(jsonSupport.write(entry.before()));
        ledgerRepository.save(row);
        List<BatchUndoLedger> all = ledgerRepository.findAllByOrderByIdAsc();
        for (int i = 0; i + UNDO_LIMIT < all.size(); i++) {
            ledgerRepository.delete(all.get(i));
        }
    }

    private UndoEntry requireUndoEntry(Long projectId, String batchId) {
        BatchUndoLedger row = ledgerRepository.findByBatchId(batchId).orElse(null);
        if (row == null) {
            throw new IllegalArgumentException("回滚批次不存在或已过期：台账仅保留最近 " + UNDO_LIMIT
                    + " 批，更早批次已淘汰");
        }
        if (!Objects.equals(row.getProjectId(), projectId)) {
            throw new NotFoundException("回滚批次不存在");
        }
        Map<Long, HttpRuleRequest> before = jsonSupport.read(row.getPayload(), UNDO_PAYLOAD);
        return new UndoEntry(row.getBatchId(), row.getProjectId(), row.getScope(),
                before == null ? Map.of() : before, row.getCreatedAt());
    }

    private HttpRuleRequest restoreScope(String scope, HttpRuleRequest current, HttpRuleRequest before) {
        if ("CONDITIONS".equals(scope)) {
            return withConditions(current, before.matchConditions());
        }
        return new HttpRuleRequest(current.name(), current.path(), current.method(),
                current.matchHeaders(), current.matchQuery(), current.bodyMatchType(),
                current.bodyMatchValue(), before.statusCode(), before.contentType(),
                before.responseBody(), before.responseHeaders(), before.delayMs(),
                current.priority(), current.enabled(), current.environmentId(), current.expiresAt(),
                current.permanent(), current.sourceIps(), current.targetHost(), current.matchBody(),
                before.responseSequence(), current.matchConditions(), before.faultInjection());
    }

    private boolean scopeEquals(String scope, HttpRuleRequest before, HttpRuleRequest current) {
        if ("CONDITIONS".equals(scope)) {
            return Objects.equals(before.matchConditions() == null ? List.of() : before.matchConditions(),
                    current.matchConditions() == null ? List.of() : current.matchConditions());
        }
        return Objects.equals(before.statusCode(), current.statusCode())
                && Objects.equals(nullToEmpty(before.contentType()), nullToEmpty(current.contentType()))
                && Objects.equals(nullToEmpty(before.responseBody()), nullToEmpty(current.responseBody()))
                && Objects.equals(before.responseHeaders() == null ? Map.of() : before.responseHeaders(),
                        current.responseHeaders() == null ? Map.of() : current.responseHeaders())
                && Objects.equals(before.delayMs(), current.delayMs())
                && Objects.equals(before.faultInjection(), current.faultInjection())
                && Objects.equals(before.responseSequence(), current.responseSequence());
    }

    private List<String> outOfScopeChanges(String scope, HttpRuleRequest before, HttpRuleRequest current) {
        Set<String> inScope = "CONDITIONS".equals(scope)
                ? Set.of("附加条件")
                : Set.of("状态码", "内容类型", "响应体", "响应头", "延迟", "故障注入", "响应序列");
        List<String> changed = new ArrayList<>();
        Object[][] fields = {
                {"名称", before.name(), current.name()},
                {"路径", before.path(), current.path()},
                {"方法", before.method(), current.method()},
                {"请求头匹配", before.matchHeaders(), current.matchHeaders()},
                {"查询参数匹配", before.matchQuery(), current.matchQuery()},
                {"请求体匹配", before.bodyMatchType() + "|" + before.bodyMatchValue(),
                        current.bodyMatchType() + "|" + current.bodyMatchValue()},
                {"状态码", before.statusCode(), current.statusCode()},
                {"内容类型", nullToEmpty(before.contentType()), nullToEmpty(current.contentType())},
                {"响应体", nullToEmpty(before.responseBody()), nullToEmpty(current.responseBody())},
                {"响应头", before.responseHeaders(), current.responseHeaders()},
                {"延迟", before.delayMs(), current.delayMs()},
                {"优先级", before.priority(), current.priority()},
                {"启用", before.enabled(), current.enabled()},
                {"过期时间", before.expiresAt(), current.expiresAt()},
                {"永久有效", before.permanent(), current.permanent()},
                {"来源 IP", before.sourceIps(), current.sourceIps()},
                {"转发目标", before.targetHost(), current.targetHost()},
                {"请求体透传", before.matchBody(), current.matchBody()},
                {"响应序列", before.responseSequence(), current.responseSequence()},
                {"附加条件", before.matchConditions(), current.matchConditions()},
                {"故障注入", before.faultInjection(), current.faultInjection()},
        };
        for (Object[] field : fields) {
            if (inScope.contains((String) field[0])) {
                continue;
            }
            if (!Objects.equals(field[1], field[2])) {
                changed.add((String) field[0]);
            }
        }
        return changed;
    }

    private String summaryOf(String scope, HttpRuleRequest request) {
        if ("CONDITIONS".equals(scope)) {
            List<MatchCondition> conditions = request.matchConditions() == null
                    ? List.of() : request.matchConditions();
            if (conditions.isEmpty()) {
                return "无附加条件";
            }
            StringBuilder sb = new StringBuilder(conditions.size() + " 个条件：");
            conditions.stream().limit(3).forEach(condition -> sb.append('[').append(condition.source())
                    .append(' ').append(condition.field()).append(' ').append(condition.operator())
                    .append(' ').append(condition.value()).append("] "));
            if (conditions.size() > 3) {
                sb.append("…");
            }
            return sb.toString().trim();
        }
        StringBuilder sb = new StringBuilder();
        sb.append(request.statusCode()).append(" · ")
                .append(nullToEmpty(request.contentType())).append(" · 响应体 ")
                .append(nullToEmpty(request.responseBody()).length()).append(" 字符");
        if (request.delayMs() != null && request.delayMs() > 0) {
            sb.append(" · 延迟 ").append(request.delayMs()).append("ms");
        }
        if (request.faultInjection() != null) {
            sb.append(" · 故障 ").append(request.faultInjection().mode());
            if (request.faultInjection().holdMs() != null && request.faultInjection().holdMs() > 0) {
                sb.append(' ').append(request.faultInjection().holdMs()).append("ms");
            }
        }
        if (request.responseSequence() != null) {
            sb.append(" · 响应序列 ").append(request.responseSequence().steps().size()).append(" 步");
        }
        return sb.toString();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    // ------------------------------------------------------------------ shared helpers

    private Environment resolveEnvironment(Long projectId, Long environmentId) {
        projectService.get(projectId);
        if (environmentId == null) {
            return projectService.ensureDefaultEnvironment(projectId);
        }
        return projectService.requireProjectEnvironment(projectId, environmentId);
    }

    private List<HttpMockRule> loadRulesForUpdate(Long projectId, List<Long> ruleIds) {
        if (ruleIds == null || ruleIds.isEmpty()) {
            throw new IllegalArgumentException("请选择至少 1 条规则");
        }
        LinkedHashSet<Long> ids = new LinkedHashSet<>();
        for (Long id : ruleIds) {
            if (id != null) {
                ids.add(id);
            }
        }
        if (ids.isEmpty()) {
            throw new IllegalArgumentException("请选择至少 1 条规则");
        }
        List<HttpMockRule> rules = new ArrayList<>();
        for (Long id : ids) {
            HttpMockRule rule = ruleRepository.findById(id)
                    .orElseThrow(() -> new NotFoundException("HTTP rule " + id + " not found"));
            if (!Objects.equals(projectId, rule.getProjectId())) {
                throw new NotFoundException("HTTP rule " + id + " not found");
            }
            Environment environment = projectService.requireProjectEnvironment(projectId,
                    rule.getEnvironmentId());
            // Production rejects every batch write, including dry-run and disabled rules.
            ProductionGuard.requireMockAllowed(environment, "批量修改规则");
            rules.add(rule);
        }
        return rules;
    }

    private List<Map<String, Object>> shadowedRules(Long projectId, List<HttpMockRule> selected) {
        List<Map<String, Object>> shadowed = new ArrayList<>();
        Set<Long> selectedIds = new LinkedHashSet<>();
        for (HttpMockRule rule : selected) {
            selectedIds.add(rule.getId());
        }
        Map<Long, List<HttpMockRule>> envRules = new LinkedHashMap<>();
        for (HttpMockRule rule : selected) {
            List<HttpMockRule> pool = envRules.computeIfAbsent(rule.getEnvironmentId(),
                    envId -> ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                            projectId, envId));
            for (HttpMockRule other : pool) {
                if (Objects.equals(other.getId(), rule.getId()) || !other.isEnabled()) {
                    continue;
                }
                if (other.getExpiresAt() != null && !other.getExpiresAt().isAfter(Instant.now())) {
                    continue;
                }
                if (!Objects.equals(other.getTargetHost(), rule.getTargetHost())) {
                    continue;
                }
                if (!methodMatches(rule.getMethod(), other.getMethod())) {
                    continue;
                }
                if (!pathPatternsOverlap(rule.getPath(), other.getPath())) {
                    continue;
                }
                int otherPriority = other.getPriority();
                int rulePriority = rule.getPriority();
                boolean wins = otherPriority > rulePriority
                        || (otherPriority == rulePriority && isMoreSpecificPath(other.getPath(), rule.getPath()));
                if (!wins) {
                    continue;
                }
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("ruleId", rule.getId());
                entry.put("name", rule.getName());
                entry.put("method", rule.getMethod());
                entry.put("path", rule.getPath());
                entry.put("selection", selectedIds.contains(other.getId()) ? "selected" : "existing");
                Map<String, Object> by = new LinkedHashMap<>();
                by.put("ruleId", other.getId());
                by.put("name", other.getName());
                by.put("method", other.getMethod());
                by.put("path", other.getPath());
                by.put("priority", other.getPriority());
                entry.put("shadowedBy", by);
                shadowed.add(entry);
                break;
            }
        }
        return shadowed;
    }

    private HttpRuleRequest withConditions(HttpRuleRequest base, List<MatchCondition> conditions) {
        return new HttpRuleRequest(base.name(), base.path(), base.method(), base.matchHeaders(),
                base.matchQuery(), base.bodyMatchType(), base.bodyMatchValue(), base.statusCode(),
                base.contentType(), base.responseBody(), base.responseHeaders(), base.delayMs(),
                base.priority(), base.enabled(), base.environmentId(), base.expiresAt(),
                base.permanent(), base.sourceIps(), base.targetHost(), base.matchBody(),
                base.responseSequence(), conditions, base.faultInjection());
    }

    private HttpRuleRequest withResponse(HttpRuleRequest base, int statusCode, String contentType,
                                         String responseBody, Map<String, List<String>> responseHeaders,
                                         Integer delayMs, FaultInjection faultInjection) {
        return new HttpRuleRequest(base.name(), base.path(), base.method(), base.matchHeaders(),
                base.matchQuery(), base.bodyMatchType(), base.bodyMatchValue(), statusCode,
                contentType, responseBody, responseHeaders, delayMs, base.priority(), base.enabled(),
                base.environmentId(), base.expiresAt(), base.permanent(), base.sourceIps(),
                base.targetHost(), base.matchBody(), null, base.matchConditions(), faultInjection);
    }

    private HttpRuleRequest withEnvironment(HttpRuleRequest request, Long environmentId) {
        if (Objects.equals(request.environmentId(), environmentId)) {
            return request;
        }
        return new HttpRuleRequest(request.name(), request.path(), request.method(),
                request.matchHeaders(), request.matchQuery(), request.bodyMatchType(),
                request.bodyMatchValue(), request.statusCode(), request.contentType(),
                request.responseBody(), request.responseHeaders(), request.delayMs(),
                request.priority(), request.enabled(), environmentId, request.expiresAt(),
                request.permanent(), request.sourceIps(), request.targetHost(), request.matchBody(),
                request.responseSequence(), request.matchConditions(), request.faultInjection());
    }

    private String normalizeMethod(String raw) {
        if (raw == null || raw.isBlank()) {
            return "ANY";
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private String cleanName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return truncate(raw.trim(), MAX_NAME_LENGTH);
    }

    private String defaultExactName(String method, String path) {
        String[] segments = path.split("/");
        String last = "";
        for (int i = segments.length - 1; i >= 0; i--) {
            String segment = segments[i];
            if (segment.isEmpty() || "*".equals(segment) || "**".equals(segment)
                    || (segment.startsWith("{") && segment.endsWith("}"))) {
                continue;
            }
            last = segment;
            break;
        }
        String cleaned = last.replaceAll("[{}:]", "").replaceAll("[-_]+", " ").trim();
        if (cleaned.isEmpty()) {
            cleaned = "接口";
        }
        return truncate(cleaned + " Mock", MAX_NAME_LENGTH);
    }

    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException("幂等键不能超过 " + MAX_IDEMPOTENCY_KEY_LENGTH + " 个字符");
        }
        return key;
    }

    private String cacheKey(Long projectId, String action, String key) {
        return projectId + ":" + action + ":" + key;
    }

    private CachedBatch liveCache(String key) {
        CachedBatch cached = idempotencyCache.get(key);
        if (cached != null && !cached.expiresAt().isAfter(Instant.now())) {
            idempotencyCache.remove(key);
            return null;
        }
        return cached;
    }

    /** Caller holds {@link #idempotencyMonitor}; keeps the replay cache bounded. */
    private void storeCache(String key, CachedBatch batch) {
        if (idempotencyCache.size() >= 512) {
            Instant now = Instant.now();
            idempotencyCache.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
            while (idempotencyCache.size() >= 512) {
                var iterator = idempotencyCache.keySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
        }
        idempotencyCache.put(key, batch);
    }

    /** Mirror the MVC bean-validation limits for batch rules (nested lists are not @Valid). */
    private void validateCandidate(HttpMockRule candidate) {
        if (candidate.getName() == null || candidate.getName().isBlank()) {
            throw new IllegalArgumentException("规则名称不能为空");
        }
        if (candidate.getName().length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("规则名称不能超过 " + MAX_NAME_LENGTH + " 个字符");
        }
        if (candidate.getPath() == null || candidate.getPath().isEmpty()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        if (candidate.getPath().length() > 512) {
            throw new IllegalArgumentException("路径不能超过 512 个字符");
        }
        if (candidate.getContentType() != null && candidate.getContentType().length() > 128) {
            throw new IllegalArgumentException("Content-Type 不能超过 128 个字符");
        }
    }

    private String conditionFingerprint(List<Long> ruleIds, List<MatchCondition> conditions) {
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("ruleIds", ruleIds);
        fp.put("conditions", conditions);
        return jsonSupport.write(fp);
    }

    private String responseFingerprint(List<Long> ruleIds, Integer statusCode, String contentType,
                                       String responseBody, Map<String, List<String>> headers,
                                       Integer delayMs, FaultInjection faultInjection) {
        Map<String, Object> fp = new LinkedHashMap<>();
        fp.put("ruleIds", ruleIds);
        fp.put("statusCode", statusCode);
        fp.put("contentType", contentType);
        fp.put("responseBody", responseBody);
        fp.put("responseHeaders", headers);
        fp.put("delayMs", delayMs);
        // Replaying the same idempotency key with a different fault is a different request.
        fp.put("faultInjection", faultInjection);
        return jsonSupport.write(fp);
    }

    // ------------------------------------------------------------------ path matching

    private static boolean methodMatches(String a, String b) {
        String left = a == null ? "GET" : a.toUpperCase(Locale.ROOT);
        String right = b == null ? "GET" : b.toUpperCase(Locale.ROOT);
        return "ANY".equals(left) || "ANY".equals(right) || left.equals(right);
    }

    /** True when at least one concrete request path can match both patterns. */
    static boolean pathPatternsOverlap(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        String[] left = patternSegments(a);
        String[] right = patternSegments(b);
        Boolean[][] memo = new Boolean[left.length + 1][right.length + 1];
        return segmentsIntersect(left, right, 0, 0, memo);
    }

    private static String[] patternSegments(String pattern) {
        String path = pattern.trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if ("/".equals(path)) {
            return new String[0];
        }
        return path.substring(1).split("/");
    }

    private static boolean segmentsIntersect(String[] left, String[] right, int i, int j,
                                             Boolean[][] memo) {
        if (memo[i][j] != null) {
            return memo[i][j];
        }
        boolean result;
        if (i == left.length && j == right.length) {
            result = true;
        } else if (i == left.length) {
            result = "**".equals(right[j]) && segmentsIntersect(left, right, i, j + 1, memo);
        } else if (j == right.length) {
            result = "**".equals(left[i]) && segmentsIntersect(left, right, i + 1, j, memo);
        } else if ("**".equals(left[i])) {
            result = segmentsIntersect(left, right, i + 1, j, memo)
                    || segmentsIntersect(left, right, i, j + 1, memo);
        } else if ("**".equals(right[j])) {
            result = segmentsIntersect(left, right, i, j + 1, memo)
                    || segmentsIntersect(left, right, i + 1, j, memo);
        } else if (segmentsCompatible(left[i], right[j])) {
            result = segmentsIntersect(left, right, i + 1, j + 1, memo);
        } else {
            result = false;
        }
        memo[i][j] = result;
        return result;
    }

    private static boolean segmentsCompatible(String a, String b) {
        return a.equals(b)
                || "*".equals(a) || "*".equals(b)
                || (a.startsWith("{") && a.endsWith("}"))
                || (b.startsWith("{") && b.endsWith("}"));
    }

    private static boolean isMoreSpecificPath(String candidatePath, String rulePath) {
        String[] candidate = patternSegments(candidatePath);
        String[] rule = patternSegments(rulePath);
        return literalCount(candidate) > literalCount(rule)
                || (literalCount(candidate) == literalCount(rule)
                && wildcardCount(candidate) < wildcardCount(rule));
    }

    private static int literalCount(String[] segments) {
        int count = 0;
        for (String segment : segments) {
            if (!"*".equals(segment) && !"**".equals(segment)
                    && !(segment.startsWith("{") && segment.endsWith("}"))) {
                count++;
            }
        }
        return count;
    }

    private static int wildcardCount(String[] segments) {
        int count = 0;
        for (String segment : segments) {
            if ("*".equals(segment) || "**".equals(segment)
                    || (segment.startsWith("{") && segment.endsWith("}"))) {
                count++;
            }
        }
        return count;
    }
}
