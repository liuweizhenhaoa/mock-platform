package com.example.mockplatform.service;

import com.example.mockplatform.dto.HarImportRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * HAR 流量文件导入（R27）：把浏览器 DevTools 导出的 HAR（{@code log.entries}）转成停用的
 * HTTP 规则草稿。
 *
 * <p>与录制批量转规则（R24）共用 {@link TrafficRuleDraftSupport} 的脱敏、冲突与合并语义：
 * 预检零写入；提交单事务；敏感值按值脱敏（手机号/身份证/卡号/邮箱/JWT/凭证/敏感字段名），
 * 敏感路径段泛化为 {@code *}，敏感响应头丢弃；新规则默认停用。HAR 语义补充：只接受 http/https
 * 请求；失败请求（无响应/status=0）、base64 或二进制 mime、超过 2MB 的响应逐条跳过并给出稳定
 * 原因码；同 method+path+目标服务在 HAR 内重复时按时间顺序保留最后一条（最新一次）。</p>
 */
@Service
public class HarImportService {

    public static final int MAX_ENTRIES = 200;
    public static final int MAX_RESPONSE_BODY_CHARS = 2 * 1024 * 1024;
    static final Set<String> STRATEGIES = Set.of("skip", "overwrite", "duplicate");

    private final HttpMockRuleRepository ruleRepository;
    private final HttpRuleService ruleService;
    private final TransactionTemplate transaction;

    public HarImportService(HttpMockRuleRepository ruleRepository,
                            HttpRuleService ruleService,
                            PlatformTransactionManager transactionManager) {
        this.ruleRepository = ruleRepository;
        this.ruleService = ruleService;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ public API

    public Map<String, Object> preview(Long projectId, Environment environment, HarImportRequest request) {
        ProductionGuard.requireMockAllowed(environment, "HAR 导入转规则");
        Plan plan = plan(projectId, environment, request);
        return response(environment, plan, true);
    }

    public Map<String, Object> commit(Long projectId, Environment environment, HarImportRequest request) {
        ProductionGuard.requireMockAllowed(environment, "HAR 导入转规则");
        Plan plan = plan(projectId, environment, request);
        Map<String, Object> body = transaction.execute(status -> {
            List<Map<String, Object>> results = new ArrayList<>();
            for (PlannedUpdate update : plan.updates()) {
                HttpMockRule rule = ruleService.update(update.ruleId(), update.request(), true,
                        "HAR 导入转规则（覆盖响应）");
                results.add(resultRow("updated", rule, update.view()));
            }
            for (PlannedCreate create : plan.creates()) {
                HttpMockRule rule = ruleService.create(projectId, create.request(), true,
                        "HAR 导入转规则（默认停用）");
                results.add(resultRow("created", rule, create.view()));
            }
            Map<String, Object> out = new LinkedHashMap<>(response(environment, plan, false));
            out.put("results", results);
            out.put("message", results.isEmpty()
                    ? "没有可写入的 HAR 记录（全部被跳过），已有规则未被改动"
                    : "已从 HAR 生成/更新 " + results.size() + " 条规则，敏感值已按模式脱敏；新规则默认停用");
            return out;
        });
        return body == null ? Map.of() : body;
    }

    // ------------------------------------------------------------------ planning

    private record PlannedRule(int entryIndex, String action, String name, String method, String path,
                               int statusCode, String contentType, int responseChars,
                               List<SensitiveValueMasker.Masking> maskings,
                               Long existingRuleId, String existingRuleName) {
    }

    private record PlannedCreate(PlannedRule view, HttpRuleRequest request) {
    }

    private record PlannedUpdate(PlannedRule view, Long ruleId, HttpRuleRequest request) {
    }

    private record Plan(String strategy, int requested, List<PlannedRule> candidates,
                        List<Map<String, Object>> skipped, List<String> warnings,
                        List<PlannedCreate> creates, List<PlannedUpdate> updates) {
    }

    /** 解析后的单条 HAR 条目（跳过项已经在 skipped 里，不在这里）。 */
    private record Parsed(int entryIndex, String method, String path, String targetHost, int status,
                          String contentType, String body, Map<String, List<String>> headers,
                          TrafficRuleDraftSupport.Source source) {
    }

    private Plan plan(Long projectId, Environment environment, HarImportRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("HAR 导入请求体不能为空");
        }
        String strategy = normalizeStrategy(request.conflictStrategy());
        JsonNode entries = requireEntries(request.har());
        int total = entries.size();
        if (total > MAX_ENTRIES) {
            throw new IllegalArgumentException("一次最多导入 " + MAX_ENTRIES + " 条 HAR 记录（当前 " + total + " 条）");
        }

        List<Map<String, Object>> skipped = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        // 1) 解析每条条目：格式/协议/响应校验（失败逐条跳过，不让一条脏数据毁掉整包）。
        List<Parsed> parsed = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            int entryIndex = i + 1;
            JsonNode entry = entries.get(i);
            Parsed item = parseEntry(entry, entryIndex, skipped);
            if (item != null) {
                parsed.add(item);
            }
        }

        // 2) HAR 内重复：同 method+原始 path+目标服务保留「最后一条」（HAR 按时间顺序，最后=最新）。
        Map<String, Integer> lastIndexByIdentity = new LinkedHashMap<>();
        for (Parsed item : parsed) {
            String key = TrafficRuleDraftSupport.identityKey(item.method(), item.path(), item.targetHost());
            lastIndexByIdentity.put(key, item.entryIndex());
        }
        List<Parsed> kept = new ArrayList<>();
        for (Parsed item : parsed) {
            String key = TrafficRuleDraftSupport.identityKey(item.method(), item.path(), item.targetHost());
            int keepIndex = lastIndexByIdentity.get(key);
            if (keepIndex != item.entryIndex()) {
                skipped.add(skipRow(item.entryIndex(), "BATCH_DUPLICATE",
                        "与 HAR 中第 " + keepIndex + " 条重复（同 method+path+目标服务），按最后一条转换",
                        "keptEntryIndex", keepIndex));
                continue;
            }
            kept.add(item);
        }

        List<HttpMockRule> existingRules = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId());
        List<PlannedRule> candidates = new ArrayList<>();
        List<PlannedCreate> creates = new ArrayList<>();
        List<PlannedUpdate> updates = new ArrayList<>();
        Set<String> plannedIdentities = new LinkedHashSet<>();

        for (Parsed item : kept) {
            TrafficRuleDraftSupport.Conversion conversion = TrafficRuleDraftSupport.convert(item.source());
            if (conversion.error() != null) {
                skipped.add(skipRow(item.entryIndex(), conversion.errorCode(), conversion.error(),
                        "method", conversion.method() == null ? item.method() : conversion.method(),
                        "path", SensitiveValueMasker.maskPath(item.path()).text()));
                continue;
            }
            conversion = withPrefix(conversion, "HAR ");
            String plannedKey = TrafficRuleDraftSupport.identityKey(conversion.method(), conversion.path(),
                    conversion.targetHost());
            if (!plannedIdentities.add(plannedKey)) {
                skipped.add(skipRow(item.entryIndex(), "BATCH_DUPLICATE",
                        "脱敏泛化后与本次已生成的候选规则重复（" + conversion.method() + " "
                                + conversion.path() + "），只保留一条",
                        "method", conversion.method(), "path", conversion.path()));
                continue;
            }
            boolean pathGeneralized = conversion.maskings().stream()
                    .anyMatch(masking -> "path".equals(masking.where()));
            if (pathGeneralized) {
                warnings.add("规则「" + conversion.name() + "」：路径中的敏感段已泛化为 * 通配段");
            }
            HttpMockRule conflict = TrafficRuleDraftSupport.findConflict(existingRules,
                    conversion.method(), conversion.path(), conversion.targetHost());
            if (conflict != null && "skip".equals(strategy)) {
                skipped.add(skipRow(item.entryIndex(), "EXISTING_RULE",
                        "已存在同 method+path+目标服务的规则，默认跳过（未改动已有规则）",
                        "existingRuleId", conflict.getId(),
                        "existingRuleName", conflict.getName(),
                        "method", conversion.method(), "path", conversion.path()));
                continue;
            }
            if (conflict != null && "overwrite".equals(strategy)
                    && TrafficRuleDraftSupport.isComplex(conflict)) {
                skipped.add(skipRow(item.entryIndex(), "EXISTING_COMPLEX",
                        "已有规则配置了响应序列或故障注入，批量覆盖会误伤，请人工合并",
                        "existingRuleId", conflict.getId(),
                        "existingRuleName", conflict.getName()));
                continue;
            }
            if (conflict != null && "overwrite".equals(strategy)) {
                HttpRuleRequest merged = TrafficRuleDraftSupport.mergeResponse(
                        ruleService.snapshotOf(conflict), conversion);
                try {
                    ruleService.prepareCandidate(projectId, merged);
                } catch (IllegalArgumentException invalid) {
                    skipped.add(skipRow(item.entryIndex(), "CANDIDATE_INVALID",
                            "合并后的规则未通过校验：" + invalid.getMessage()));
                    continue;
                }
                PlannedRule view = new PlannedRule(item.entryIndex(), "update", conversion.name(),
                        conversion.method(), conversion.path(), conversion.statusCode(),
                        conversion.contentType(), conversion.body().length(), conversion.maskings(),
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
                skipped.add(skipRow(item.entryIndex(), "CANDIDATE_INVALID",
                        "生成的规则未通过校验：" + invalid.getMessage()));
                continue;
            }
            PlannedRule view = new PlannedRule(item.entryIndex(),
                    conflict != null ? "create-duplicate" : "create", conversion.name(),
                    conversion.method(), conversion.path(), conversion.statusCode(),
                    conversion.contentType(), conversion.body().length(), conversion.maskings(),
                    conflict == null ? null : conflict.getId(),
                    conflict == null ? null : conflict.getName());
            creates.add(new PlannedCreate(view, candidateRequest));
            candidates.add(view);
        }
        warnings.add("生成的规则默认停用且不设过期；导入只读取 HAR，不会写入录制列表或调用日志");
        return new Plan(strategy, total, candidates, skipped,
                List.copyOf(new LinkedHashSet<>(warnings)), creates, updates);
    }

    // ------------------------------------------------------------------ HAR parsing

    private static JsonNode requireEntries(JsonNode har) {
        if (har == null || !har.isObject()) {
            throw new IllegalArgumentException("HAR 文件格式不合法：请求体需要是 HAR JSON 对象");
        }
        JsonNode log = har.path("log");
        if (!log.isObject()) {
            throw new IllegalArgumentException("HAR 文件格式不合法：缺少 log 对象");
        }
        JsonNode entries = log.path("entries");
        if (!entries.isArray()) {
            throw new IllegalArgumentException("HAR 文件格式不合法：缺少 log.entries 数组");
        }
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("HAR 里没有可导入的请求记录（log.entries 为空）");
        }
        return entries;
    }

    private Parsed parseEntry(JsonNode entry, int entryIndex, List<Map<String, Object>> skipped) {
        if (entry == null || !entry.isObject()) {
            skipped.add(skipRow(entryIndex, "INVALID_ENTRY", "HAR 条目不是对象，已跳过"));
            return null;
        }
        JsonNode request = entry.path("request");
        String rawUrl = request.path("url").asText("");
        if (!request.isObject() || rawUrl.isBlank()) {
            skipped.add(skipRow(entryIndex, "INVALID_ENTRY", "HAR 条目缺少 request.url，已跳过"));
            return null;
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException e) {
            skipped.add(skipRow(entryIndex, "UNSUPPORTED_URL", "request.url 不是合法 URL，已跳过"));
            return null;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            skipped.add(skipRow(entryIndex, "UNSUPPORTED_URL",
                    "只支持 http/https 请求的 HAR 记录（当前协议：" + (scheme.isEmpty() ? "未知" : scheme) + "）"));
            return null;
        }
        String method = request.path("method").asText("");
        if (method.isBlank()) {
            method = "GET";
        }
        JsonNode response = entry.path("response");
        int status = response.path("status").asInt(0);
        if (!response.isObject() || status <= 0) {
            skipped.add(skipRow(entryIndex, "NO_RESPONSE", "该条没有响应（请求失败或未完成），无法生成 mock"));
            return null;
        }
        JsonNode content = response.path("content");
        if (!content.isObject()) {
            skipped.add(skipRow(entryIndex, "RESPONSE_SKIPPED", "HAR 条目没有响应体（content 缺失）"));
            return null;
        }
        String encoding = content.path("encoding").asText("");
        if ("base64".equalsIgnoreCase(encoding)) {
            skipped.add(skipRow(entryIndex, "RESPONSE_BINARY",
                    "响应体以 base64 编码（二进制），不适合转成 mock 规则"));
            return null;
        }
        String body = content.path("text").isTextual() ? content.path("text").asText() : "";
        if (body.length() > MAX_RESPONSE_BODY_CHARS) {
            skipped.add(skipRow(entryIndex, "RESPONSE_TOO_LARGE",
                    "响应体超过 " + (MAX_RESPONSE_BODY_CHARS / 1024 / 1024) + "MB，不适合转成 mock 规则"));
            return null;
        }
        String mimeType = content.path("mimeType").asText("");
        if (mimeType.isBlank()) {
            mimeType = null;
        }
        Map<String, List<String>> headers = readHeaders(response.path("headers"));
        String rawPath = uri.getRawPath();
        if (rawPath == null || rawPath.isEmpty()) {
            rawPath = "/";
        }
        String targetHost = uri.getHost();
        TrafficRuleDraftSupport.Source source = new TrafficRuleDraftSupport.Source(
                (long) entryIndex, method, rawPath, targetHost, status, mimeType, body, headers,
                false, false);
        return new Parsed(entryIndex, method, rawPath, targetHost, status, mimeType, body, headers, source);
    }

    private static Map<String, List<String>> readHeaders(JsonNode headerArray) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (headerArray == null || !headerArray.isArray()) {
            return out;
        }
        for (JsonNode header : headerArray) {
            if (!header.isObject()) {
                continue;
            }
            String name = header.path("name").asText("");
            if (name.isBlank()) {
                continue;
            }
            String value = header.path("value").asText("");
            out.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
        }
        return out;
    }

    private static TrafficRuleDraftSupport.Conversion withPrefix(
            TrafficRuleDraftSupport.Conversion conversion, String prefix) {
        String name = prefix + conversion.method() + " " + conversion.path();
        if (name.length() > 128) {
            name = name.substring(0, 128);
        }
        return new TrafficRuleDraftSupport.Conversion(conversion.error(), conversion.errorCode(), name,
                conversion.method(), conversion.path(), conversion.targetHost(), conversion.statusCode(),
                conversion.contentType(), conversion.body(), conversion.responseHeaders(),
                conversion.maskings());
    }

    private static String normalizeStrategy(String raw) {
        String strategy = raw == null || raw.isBlank() ? "skip" : raw.trim().toLowerCase(Locale.ROOT);
        if (!STRATEGIES.contains(strategy)) {
            throw new IllegalArgumentException("冲突策略只支持 skip / overwrite / duplicate");
        }
        return strategy;
    }

    // ------------------------------------------------------------------ response shaping

    private static Map<String, Object> skipRow(int entryIndex, String reasonCode, String reason,
                                               Object... extra) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("entryIndex", entryIndex);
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
        stats.put("scanned", plan.requested());
        stats.put("candidates", plan.creates().size() + plan.updates().size());
        stats.put("creates", plan.creates().size());
        stats.put("updates", plan.updates().size());
        stats.put("skipped", plan.skipped().size());
        stats.put("maskedKinds", kinds);

        List<Map<String, Object>> candidateRows = new ArrayList<>();
        for (PlannedRule view : plan.candidates()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("entryIndex", view.entryIndex());
            row.put("action", view.action());
            row.put("name", view.name());
            row.put("method", view.method());
            row.put("path", view.path());
            row.put("statusCode", view.statusCode());
            row.put("contentType", view.contentType());
            row.put("responseChars", view.responseChars());
            row.put("maskings", maskingRows(view.maskings()));
            if (view.existingRuleId() != null) {
                row.put("existingRuleId", view.existingRuleId());
                row.put("existingRuleName", view.existingRuleName());
            }
            candidateRows.add(row);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("source", "har");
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
        row.put("entryIndex", view.entryIndex());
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
