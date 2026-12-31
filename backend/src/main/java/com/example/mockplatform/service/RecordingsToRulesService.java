package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.RecordingsToRulesRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.ToRulesIdempotencyRecord;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MockRecordingRepository;
import com.example.mockplatform.repository.ToRulesIdempotencyRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Batch-converts recorded traffic into disabled mock rule drafts (backlog #1 / R24).
 *
 * <p>Preview and commit run the exact same plan: select recordings, value-pattern redact
 * (phone / ID card / card / e-mail / JWT / Bearer), generalize sensitive path segments to a
 * {@code *} wildcard, deduplicate within the batch (newest wins) and resolve conflicts against
 * existing rules with the chosen strategy. Preview never writes; commit runs all rule writes in
 * one transaction so a failing row rolls the whole batch back.
 *
 * <p>Deterministic semantics:
 * <ul>
 *   <li>Sensitive plaintext never reaches the rule store: values become {@code <REDACTED:kind>}
 *       placeholders, whole sensitive path segments become {@code *} wildcards.</li>
 *   <li>{@code skip} (default) leaves existing rules untouched; {@code overwrite} merges by
 *       replacing only the response fields of the existing rule (name/conditions/enabled stay
 *       as-is); {@code duplicate} creates an extra disabled draft beside it.</li>
 *   <li>Recordings whose response was skipped or is binary are refused with stable reason
 *       codes; truncated responses convert with a warning because the body is incomplete.</li>
 *   <li>Existing rules carrying a response sequence or fault injection are never auto-merged
 *       (reason {@code EXISTING_COMPLEX}); merge them by hand.</li>
 * </ul>
 */
@Service
public class RecordingsToRulesService {

    public static final int MAX_CONVERSION = 200;
    static final Set<String> STRATEGIES = Set.of("skip", "overwrite", "duplicate");
    /** 幂等键字符集：与 HTTP 头值友好，允许字母数字与 . _ : -，长度 1–128（DTO 已限 128）。 */
    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private static final List<String> BINARY_CONTENT_HINTS = List.of(
            "image/", "audio/", "video/", "application/pdf", "application/zip",
            "application/gzip", "application/octet-stream", "application/x-protobuf");

    private final MockRecordingRepository recordingRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final HttpRuleService ruleService;
    private final JsonSupport jsonSupport;
    private final TransactionTemplate transaction;
    private final ToRulesIdempotencyRepository idempotencyRepository;

    public RecordingsToRulesService(MockRecordingRepository recordingRepository,
                                    HttpMockRuleRepository ruleRepository,
                                    HttpRuleService ruleService,
                                    JsonSupport jsonSupport,
                                    PlatformTransactionManager transactionManager,
                                    ToRulesIdempotencyRepository idempotencyRepository) {
        this.recordingRepository = recordingRepository;
        this.ruleRepository = ruleRepository;
        this.ruleService = ruleService;
        this.jsonSupport = jsonSupport;
        this.transaction = new TransactionTemplate(transactionManager);
        this.idempotencyRepository = idempotencyRepository;
    }

    /** Read-only plan: what would be created / merged / skipped and what got redacted. */
    public Map<String, Object> preview(Long projectId, Environment environment,
                                       RecordingsToRulesRequest request) {
        ProductionGuard.requireMockAllowed(environment, "录制批量转规则");
        Plan plan = plan(projectId, environment, request);
        return response(environment, plan, true);
    }

    /**
     * Runs the same plan and writes it atomically. Returns created/updated rule ids.
     *
     * <p>R25 幂等键：请求带 {@code idempotencyKey} 时，首次提交在同一事务里写规则 + 落响应快照；
     * 同项目+环境+键再次提交且请求指纹一致时直接回放快照（{@code idempotentReplay=true}），
     * duplicate 策略重跑也不会重复生成。同键不同请求指纹返回 409，不覆盖首次快照。并发同键由
     * 唯一约束兜底：失败一方回滚后重读快照回放。
     */
    public Map<String, Object> commit(Long projectId, Environment environment,
                                      RecordingsToRulesRequest request) {
        ProductionGuard.requireMockAllowed(environment, "录制批量转规则");
        String key = normalizeIdempotencyKey(request == null ? null : request.idempotencyKey());
        String fingerprint = key == null ? null : requestFingerprint(environment, request);
        if (key != null) {
            Optional<ToRulesIdempotencyRecord> existing = idempotencyRepository
                    .findByProjectIdAndEnvironmentIdAndIdemKey(projectId, environment.getId(), key);
            if (existing.isPresent()) {
                return replay(existing.get(), fingerprint, key);
            }
        }
        Plan plan = plan(projectId, environment, request);
        Map<String, Object> body;
        try {
            body = transaction.execute(status -> {
                List<Map<String, Object>> results = new ArrayList<>();
                for (PlannedUpdate update : plan.updates()) {
                    HttpMockRule rule = ruleService.update(update.ruleId(), update.request(), true,
                            "录制批量转规则（覆盖响应）");
                    results.add(resultRow("updated", rule, update.view()));
                }
                for (PlannedCreate create : plan.creates()) {
                    HttpMockRule rule = ruleService.create(projectId, create.request(), true,
                            "录制批量转规则（默认停用）");
                    results.add(resultRow("created", rule, create.view()));
                }
                Map<String, Object> out = new LinkedHashMap<>(response(environment, plan, false));
                out.put("results", results);
                out.put("message", results.isEmpty()
                        ? "没有需要写入的录制（全部被跳过），已有规则未被改动"
                        : "已生成/更新 " + results.size() + " 条规则，敏感值已按模式脱敏；新规则默认停用");
                if (key != null) {
                    out.put("idempotencyKey", key);
                    out.put("idempotentReplay", false);
                    ToRulesIdempotencyRecord record = new ToRulesIdempotencyRecord();
                    record.setProjectId(projectId);
                    record.setEnvironmentId(environment.getId());
                    record.setIdemKey(key);
                    record.setFingerprint(fingerprint);
                    record.setResponseJson(jsonSupport.write(out));
                    record.setCreatedAt(Instant.now());
                    idempotencyRepository.saveAndFlush(record);
                }
                return out;
            });
        } catch (DataIntegrityViolationException race) {
            // 并发同键：另一个事务先落库，这里整批回滚后按快照回放（或指纹冲突 409）。
            if (key != null) {
                Optional<ToRulesIdempotencyRecord> existing = idempotencyRepository
                        .findByProjectIdAndEnvironmentIdAndIdemKey(projectId, environment.getId(), key);
                if (existing.isPresent()) {
                    return replay(existing.get(), fingerprint, key);
                }
            }
            throw race;
        }
        return body == null ? Map.of() : body;
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (!IDEMPOTENCY_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("idempotencyKey 只允许 1–128 位字母、数字与 . _ : - 字符");
        }
        return key;
    }

    /** 请求指纹：环境 + 冲突策略 + 实际来源（勾选 id 去重排序 / selector 各条件）。 */
    private static String requestFingerprint(Environment environment, RecordingsToRulesRequest request) {
        StringBuilder canonical = new StringBuilder();
        canonical.append("env=").append(environment.getId()).append('\n');
        String strategy = request.conflictStrategy() == null || request.conflictStrategy().isBlank()
                ? "skip" : request.conflictStrategy().trim().toLowerCase(Locale.ROOT);
        canonical.append("strategy=").append(strategy).append('\n');
        List<Long> ids = request.recordingIds() == null ? List.of()
                : request.recordingIds().stream().filter(Objects::nonNull).distinct().sorted().toList();
        if (!ids.isEmpty()) {
            canonical.append("ids=");
            for (int i = 0; i < ids.size(); i++) {
                if (i > 0) {
                    canonical.append(',');
                }
                canonical.append(ids.get(i));
            }
            canonical.append('\n');
        } else if (request.selector() != null) {
            RecordingsToRulesRequest.Selector selector = request.selector();
            canonical.append("selector.path=")
                    .append(selector.path() == null ? "" : selector.path().trim()).append('\n');
            String method = selector.method() == null ? "" : selector.method().trim().toUpperCase(Locale.ROOT);
            canonical.append("selector.method=").append(method).append('\n');
            canonical.append("selector.from=")
                    .append(selector.from() == null ? "" : selector.from().toString()).append('\n');
            canonical.append("selector.to=")
                    .append(selector.to() == null ? "" : selector.to().toString()).append('\n');
            canonical.append("selector.limit=")
                    .append(selector.limit() == null ? "" : selector.limit()).append('\n');
        }
        return sha256Hex(canonical.toString());
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private Map<String, Object> replay(ToRulesIdempotencyRecord record, String fingerprint, String key) {
        if (!record.getFingerprint().equals(fingerprint)) {
            throw new ConflictException(
                    "幂等键「" + key + "」已用于另一次不同的批量转换请求（来源或策略不同），请更换幂等键后重试",
                    List.of(Map.of("idempotencyKey", key)));
        }
        Map<String, Object> stored = jsonSupport.read(record.getResponseJson(), new TypeReference<>() {
        });
        Map<String, Object> body = new LinkedHashMap<>(stored);
        body.put("idempotencyKey", key);
        body.put("idempotentReplay", true);
        body.put("results", stored.getOrDefault("results", List.of()));
        body.put("message", "幂等命中：该幂等键的提交已完成，已回放上次结果，未重复生成规则");
        return body;
    }

    // ------------------------------------------------------------------ planning

    private record PlannedRule(Long recordingId, String action, String name, String method,
                               String path, int statusCode, String contentType, int responseChars,
                               boolean responseTruncated,
                               List<SensitiveValueMasker.Masking> maskings,
                               Long existingRuleId, String existingRuleName) {
    }

    private record PlannedCreate(PlannedRule view, HttpRuleRequest request) {
    }

    private record PlannedUpdate(PlannedRule view, Long ruleId, HttpRuleRequest request) {
    }

    private record Plan(String strategy, int requested, int scanned, List<PlannedRule> candidates,
                        List<Map<String, Object>> skipped, List<String> warnings,
                        List<PlannedCreate> creates, List<PlannedUpdate> updates) {
    }

    private Plan plan(Long projectId, Environment environment, RecordingsToRulesRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("批量转规则请求体不能为空");
        }
        String strategy = normalizeStrategy(request.conflictStrategy());
        List<Long> ids = request.recordingIds() == null ? List.of()
                : request.recordingIds().stream().filter(Objects::nonNull).toList();
        RecordingsToRulesRequest.Selector selector = request.selector();
        // JSON 空对象 {} 也视为 selector 提供（前端勾选模式会传 selector:null/{}），
        // 但只有带实际过滤条件才算「批量选」，否则按未提供处理，保证与 recordingIds 的互斥判定直观。
        boolean hasSelector = selector != null
                && ((selector.path() != null && !selector.path().isBlank())
                || (selector.method() != null && !selector.method().isBlank())
                || selector.from() != null || selector.to() != null || selector.limit() != null);
        if (!ids.isEmpty() && hasSelector) {
            throw new IllegalArgumentException("recordingIds 与 selector 只能二选一");
        }
        if (ids.isEmpty() && !hasSelector) {
            throw new IllegalArgumentException(selector != null
                    ? "selector 需要提供至少一个过滤条件（path / method / 时间窗 / limit），或改用 recordingIds 勾选"
                    : "请提供 recordingIds（勾选）或 selector（按条件批量选）之一");
        }
        final RecordingsToRulesRequest.Selector effectiveSelector = hasSelector ? selector : null;
        if (ids.size() > MAX_CONVERSION) {
            throw new IllegalArgumentException("一次最多转换 " + MAX_CONVERSION + " 条录制");
        }

        Instant now = Instant.now();
        List<MockRecording> live = recordingRepository
                .findByProjectIdAndEnvironmentIdOrderByRecordedAtDescIdDesc(projectId, environment.getId())
                .stream()
                .filter(item -> item.getExpiresAt() == null || item.getExpiresAt().isAfter(now))
                .toList();

        List<Map<String, Object>> skipped = new ArrayList<>();
        List<MockRecording> picked = new ArrayList<>();
        int requested;
        if (!ids.isEmpty()) {
            requested = ids.size();
            Map<Long, MockRecording> byId = new LinkedHashMap<>();
            live.forEach(item -> byId.put(item.getId(), item));
            Set<Long> seenIds = new LinkedHashSet<>();
            for (Long id : ids) {
                if (!seenIds.add(id)) {
                    continue;
                }
                MockRecording recording = byId.get(id);
                if (recording == null) {
                    skipped.add(skipRow(id, "NOT_AVAILABLE",
                            "录制不存在、属于其他环境，或已过保留期"));
                } else {
                    picked.add(recording);
                }
            }
            picked.sort((a, b) -> {
                int time = b.getRecordedAt().compareTo(a.getRecordedAt());
                return time != 0 ? time : Long.compare(b.getId(), a.getId());
            });
        } else {
            List<MockRecording> filtered = live.stream()
                    .filter(item -> matchesSelector(item, effectiveSelector)).toList();
            int limit = effectiveSelector.limit() == null || effectiveSelector.limit() <= 0
                    ? MAX_CONVERSION : Math.min(effectiveSelector.limit(), MAX_CONVERSION);
            requested = filtered.size();
            picked.addAll(filtered.stream().limit(limit).toList());
        }

        // Batch dedupe on the raw identity: same method+path+target host keeps the newest only.
        Map<String, MockRecording> kept = new LinkedHashMap<>();
        for (MockRecording recording : picked) {
            String key = identityKey(recording.getMethod(), recording.getPath(), recording.getTargetHost());
            MockRecording previous = kept.get(key);
            if (previous == null) {
                kept.put(key, recording);
            } else {
                skipped.add(skipRow(recording.getId(), "BATCH_DUPLICATE",
                        "与勾选中的更新一条录制重复（" + previous.getMethod() + " "
                                + SensitiveValueMasker.maskPath(previous.getPath()).text()
                                + "），已按最新一次转换",
                        "keptRecordingId", previous.getId()));
            }
        }

        List<HttpMockRule> existingRules = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId());

        List<PlannedRule> candidates = new ArrayList<>();
        List<PlannedCreate> creates = new ArrayList<>();
        List<PlannedUpdate> updates = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> plannedIdentities = new LinkedHashSet<>();

        for (MockRecording recording : kept.values()) {
            Conversion conversion = convert(recording);
            if (conversion.error() != null) {
                skipped.add(skipRow(recording.getId(), conversion.errorCode(), conversion.error(),
                        "method", recording.getMethod(),
                        "path", SensitiveValueMasker.maskPath(recording.getPath()).text()));
                continue;
            }
            // After masking two raw paths can collide (e.g. two phone segments -> /users/*).
            String plannedKey = identityKey(conversion.method(), conversion.path(), conversion.targetHost());
            if (!plannedIdentities.add(plannedKey)) {
                skipped.add(skipRow(recording.getId(), "BATCH_DUPLICATE",
                        "脱敏泛化后与本次已生成的候选规则重复（" + conversion.method() + " "
                                + conversion.path() + "），只保留一条",
                        "method", conversion.method(), "path", conversion.path()));
                continue;
            }
            HttpMockRule conflict = findConflict(existingRules, conversion.method(),
                    conversion.path(), conversion.targetHost());
            if (recording.isResponseTruncated()) {
                warnings.add("规则「" + conversion.name() + "」：录制时响应体已被截断，生成的 mock 内容不完整");
            }
            boolean pathGeneralized = conversion.maskings().stream()
                    .anyMatch(masking -> "path".equals(masking.where()));
            if (pathGeneralized) {
                warnings.add("规则「" + conversion.name() + "」：路径中的敏感段已泛化为 * 通配段");
            }
            if (conflict != null && "skip".equals(strategy)) {
                skipped.add(skipRow(recording.getId(), "EXISTING_RULE",
                                "已存在同 method+path+目标服务的规则，默认跳过（未改动已有规则）",
                                "existingRuleId", conflict.getId(),
                                "existingRuleName", conflict.getName(),
                                "method", conversion.method(), "path", conversion.path()));
                continue;
            }
            if (conflict != null && "overwrite".equals(strategy) && isComplex(conflict)) {
                skipped.add(skipRow(recording.getId(), "EXISTING_COMPLEX",
                                "已有规则配置了响应序列或故障注入，批量覆盖会误伤，请人工合并",
                                "existingRuleId", conflict.getId(),
                                "existingRuleName", conflict.getName()));
                continue;
            }
            if (conflict != null && "overwrite".equals(strategy)) {
                HttpRuleRequest merged = mergeResponse(ruleService.snapshotOf(conflict), conversion);
                try {
                    ruleService.prepareCandidate(projectId, merged);
                } catch (IllegalArgumentException invalid) {
                    skipped.add(skipRow(recording.getId(), "CANDIDATE_INVALID",
                            "合并后的规则未通过校验：" + invalid.getMessage()));
                    continue;
                }
                PlannedRule view = new PlannedRule(recording.getId(), "update", conversion.name(),
                        conversion.method(), conversion.path(), conversion.statusCode(),
                        conversion.contentType(), conversion.body().length(),
                        recording.isResponseTruncated(), conversion.maskings(),
                        conflict.getId(), conflict.getName());
                updates.add(new PlannedUpdate(view, conflict.getId(), merged));
                candidates.add(view);
                continue;
            }
            HttpRuleRequest candidateRequest = conversion.toRequest(environment.getId());
            try {
                ruleService.prepareCandidate(projectId, candidateRequest);
            } catch (IllegalArgumentException invalid) {
                plannedIdentities.remove(plannedKey);
                skipped.add(skipRow(recording.getId(), "CANDIDATE_INVALID",
                        "生成的规则未通过校验：" + invalid.getMessage()));
                continue;
            }
            PlannedRule view = new PlannedRule(recording.getId(),
                    conflict != null ? "create-duplicate" : "create", conversion.name(),
                    conversion.method(), conversion.path(), conversion.statusCode(),
                    conversion.contentType(), conversion.body().length(),
                    recording.isResponseTruncated(), conversion.maskings(),
                    conflict == null ? null : conflict.getId(),
                    conflict == null ? null : conflict.getName());
            creates.add(new PlannedCreate(view, candidateRequest));
            candidates.add(view);
        }
        warnings.add("生成的规则默认停用且不设过期；转换只读取录制，不会删除录制");
        return new Plan(strategy, requested, kept.size(), candidates, skipped,
                List.copyOf(new LinkedHashSet<>(warnings)), creates, updates);
    }

    // ------------------------------------------------------------------ conversion

    private record Conversion(String error, String errorCode, String name, String method, String path,
                              String targetHost, int statusCode, String contentType, String body,
                              Map<String, List<String>> responseHeaders,
                              List<SensitiveValueMasker.Masking> maskings) {

        HttpRuleRequest toRequest(Long environmentId) {
            return new HttpRuleRequest(
                    name, path, method, null, null, "NONE", null,
                    statusCode, contentType, body, responseHeaders,
                    0, 0, false, environmentId, null, true, null, targetHost,
                    null, null, null, null);
        }
    }

    private Conversion convert(MockRecording recording) {
        String method = recording.getMethod() == null || recording.getMethod().isBlank()
                ? "GET" : recording.getMethod().trim().toUpperCase(Locale.ROOT);
        String contentTypeRaw = recording.getContentType();
        String contentType = contentTypeRaw == null || contentTypeRaw.isBlank()
                ? "application/json" : contentTypeRaw;
        int semicolon = contentType.indexOf(';');
        if (semicolon > 0) {
            contentType = contentType.substring(0, semicolon).trim();
        }
        if (contentType.length() > 128) {
            contentType = contentType.substring(0, 128);
        }
        if (recording.isResponseSkipped()) {
            return new Conversion("响应体未录制（二进制或超大被跳过），无法生成有效 mock 响应",
                    "RESPONSE_SKIPPED", null, null, null, null, 0, null, null, null, List.of());
        }
        String lowerType = contentType.toLowerCase(Locale.ROOT);
        for (String hint : BINARY_CONTENT_HINTS) {
            if (lowerType.contains(hint)) {
                return new Conversion("响应是二进制类型（" + contentType + "），不适合转成 mock 规则",
                        "RESPONSE_BINARY", null, null, null, null, 0, null, null, null, List.of());
            }
        }
        SensitiveValueMasker.Result pathResult = SensitiveValueMasker.maskPath(recording.getPath());
        String path = pathResult.text() == null ? "" : pathResult.text().trim();
        if (path.isEmpty() || "/".equals(path)) {
            return new Conversion("录制路径为空或只到站点根，直接转成规则会吞掉整站请求，请手工创建",
                    "INVALID_PATH", null, null, null, null, 0, null, null, null, List.of());
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (path.length() > 512) {
            return new Conversion("录制路径超过 512 字符，无法作为规则路径",
                    "INVALID_PATH", null, null, null, null, 0, null, null, null, List.of());
        }
        SensitiveValueMasker.Result normalizedPath =
                new SensitiveValueMasker.Result(path, pathResult.maskings());
        SensitiveValueMasker.Result bodyResult = SensitiveValueMasker.maskBody(recording.getResponseBody());
        return finishConversion(recording, method, contentType, normalizedPath, bodyResult);
    }

    private Conversion finishConversion(MockRecording recording, String method, String contentType,
                                        SensitiveValueMasker.Result pathResult,
                                        SensitiveValueMasker.Result bodyResult) {
        List<SensitiveValueMasker.Masking> maskings = new ArrayList<>(pathResult.maskings());
        maskings.addAll(bodyResult.maskings());
        List<SensitiveValueMasker.Masking> headerMaskings = new ArrayList<>();
        Map<String, List<String>> headers = SensitiveValueMasker.filterHeaders(
                jsonSupport.readStringListMap(recording.getResponseHeaders()), headerMaskings);
        maskings.addAll(headerMaskings);
        String path = pathResult.text();
        String name = trim("录制 " + method + " " + path, 128);
        int status = recording.getResponseStatus() == null ? 200 : recording.getResponseStatus();
        return new Conversion(null, null, name, method, path, recording.getTargetHost(),
                status, contentType, bodyResult.text(), headers, List.copyOf(maskings));
    }

    private HttpRuleRequest mergeResponse(HttpRuleRequest snapshot, Conversion conversion) {
        return new HttpRuleRequest(
                snapshot.name(), snapshot.path(), snapshot.method(),
                snapshot.matchHeaders(), snapshot.matchQuery(),
                snapshot.bodyMatchType(), snapshot.bodyMatchValue(),
                conversion.statusCode(), conversion.contentType(), conversion.body(),
                conversion.responseHeaders(), snapshot.delayMs(), snapshot.priority(),
                snapshot.enabled(), snapshot.environmentId(), snapshot.expiresAt(),
                snapshot.permanent(), snapshot.sourceIps(), snapshot.targetHost(),
                snapshot.matchBody(), snapshot.responseSequence(),
                snapshot.matchConditions(), snapshot.faultInjection());
    }

    private static boolean isComplex(HttpMockRule rule) {
        boolean sequence = rule.getResponseSequence() != null && !rule.getResponseSequence().isEmpty();
        boolean fault = rule.getFaultInjection() != null
                && rule.getFaultInjection().mode() != null
                && !"none".equalsIgnoreCase(rule.getFaultInjection().mode());
        return sequence || fault;
    }

    private static HttpMockRule findConflict(List<HttpMockRule> rules, String method, String path,
                                             String targetHost) {
        String normalizedTarget = HttpRuleService.normalizeTargetHost(targetHost);
        for (HttpMockRule rule : rules) {
            if (rule.getMethod() != null && rule.getMethod().equalsIgnoreCase(method)
                    && Objects.equals(rule.getPath(), path)
                    && Objects.equals(rule.getTargetHost(), normalizedTarget)) {
                return rule;
            }
        }
        return null;
    }

    private static String identityKey(String method, String path, String targetHost) {
        return String.valueOf(method == null ? "GET" : method.toUpperCase(Locale.ROOT))
                + " " + path + " " + (targetHost == null ? "" : targetHost);
    }

    private static boolean matchesSelector(MockRecording item, RecordingsToRulesRequest.Selector selector) {
        if (selector.path() != null && !selector.path().isBlank()) {
            String needle = selector.path().trim().toLowerCase(Locale.ROOT);
            if (item.getPath() == null || !item.getPath().toLowerCase(Locale.ROOT).contains(needle)) {
                return false;
            }
        }
        if (selector.method() != null && !selector.method().isBlank()) {
            if (item.getMethod() == null
                    || !item.getMethod().equalsIgnoreCase(selector.method().trim())) {
                return false;
            }
        }
        Instant at = item.getRecordedAt();
        if (selector.from() != null && (at == null || at.isBefore(selector.from()))) {
            return false;
        }
        if (selector.to() != null && (at == null || at.isAfter(selector.to()))) {
            return false;
        }
        return true;
    }

    private static String normalizeStrategy(String raw) {
        String strategy = raw == null || raw.isBlank() ? "skip" : raw.trim().toLowerCase(Locale.ROOT);
        if (!STRATEGIES.contains(strategy)) {
            throw new IllegalArgumentException("冲突策略只支持 skip / overwrite / duplicate");
        }
        return strategy;
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    // ------------------------------------------------------------------ response shaping

    private static Map<String, Object> skipRow(Long recordingId, String reasonCode, String reason,
                                               Object... extra) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("recordingId", recordingId);
        row.put("reasonCode", reasonCode);
        row.put("reason", reason);
        for (int i = 0; i + 1 < extra.length; i += 2) {
            row.put(String.valueOf(extra[i]), extra[i + 1]);
        }
        return row;
    }

    private Map<String, Object> response(Environment environment, Plan plan, boolean dryRun) {
        Map<String, Integer> kinds = new LinkedHashMap<>();
        for (PlannedRule candidate : plan.candidates()) {
            for (SensitiveValueMasker.Masking masking : candidate.maskings()) {
                kinds.merge(masking.kind(), masking.count(), Integer::sum);
            }
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("requested", plan.requested());
        stats.put("scanned", plan.scanned());
        stats.put("candidates", plan.creates().size() + plan.updates().size());
        stats.put("creates", plan.creates().size());
        stats.put("updates", plan.updates().size());
        stats.put("skipped", plan.skipped().size());
        stats.put("maskedKinds", kinds);

        List<Map<String, Object>> candidateRows = new ArrayList<>();
        for (PlannedRule view : plan.candidates()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("recordingId", view.recordingId());
            row.put("action", view.action());
            row.put("name", view.name());
            row.put("method", view.method());
            row.put("path", view.path());
            row.put("statusCode", view.statusCode());
            row.put("contentType", view.contentType());
            row.put("responseChars", view.responseChars());
            row.put("responseTruncated", view.responseTruncated());
            row.put("maskings", maskingRows(view.maskings()));
            if (view.existingRuleId() != null) {
                row.put("existingRuleId", view.existingRuleId());
                row.put("existingRuleName", view.existingRuleName());
            }
            candidateRows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("environmentId", environment.getId());
        body.put("environmentCode", environment.getCode());
        body.put("conflictStrategy", plan.strategy());
        body.put("dryRun", dryRun);
        body.put("stats", stats);
        body.put("candidates", candidateRows);
        body.put("skipped", plan.skipped());
        body.put("warnings", plan.warnings());
        return body;
    }

    private Map<String, Object> resultRow(String action, HttpMockRule rule, PlannedRule view) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("action", action);
        row.put("ruleId", rule.getId());
        row.put("name", rule.getName());
        row.put("method", rule.getMethod());
        row.put("path", rule.getPath());
        row.put("enabled", rule.isEnabled());
        row.put("recordingId", view.recordingId());
        row.put("maskings", maskingRows(view.maskings()));
        return row;
    }

    private static List<Map<String, Object>> maskingRows(List<SensitiveValueMasker.Masking> maskings) {
        return maskings.stream().map(masking -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", masking.kind());
            m.put("count", masking.count());
            m.put("where", masking.where());
            return m;
        }).toList();
    }
}
