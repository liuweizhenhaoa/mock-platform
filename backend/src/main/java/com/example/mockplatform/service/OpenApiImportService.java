package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.OpenApiImportPreview;
import com.example.mockplatform.dto.OpenApiImportResult;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.security.AuditSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Preview/execute pipeline for OpenAPI imports.
 *
 * <p>Parsing lives in {@link OpenApiSpecParser}. This service adds the database view the wizard
 * needs (new / conflict / unchanged / unsupported), the sha256 guard between preview and
 * execute, and the single-transaction write loop. Rules are written exclusively through
 * {@link HttpRuleService} so version history, activity audit and the production guard keep
 * applying.</p>
 */
@Service
public class OpenApiImportService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final int MAX_MESSAGE_LENGTH = 300;

    private final HttpRuleService ruleService;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;

    public OpenApiImportService(HttpRuleService ruleService,
                                HttpMockRuleRepository ruleRepository,
                                JsonSupport jsonSupport) {
        this.ruleService = ruleService;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
    }

    public OpenApiImportPreview preview(Environment environment, byte[] bytes,
                                        OpenApiSpecParser.Options options,
                                        Instant expiresAt) {
        ProductionGuard.requireMockAllowed(environment, "从 OpenAPI 导入");
        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(parseDocument(bytes), options);
        List<PreviewRow> rows = classify(parsed, environment);
        return toPreview(sha256(bytes), parsed, rows, environment, expiresAt);
    }

    @Transactional
    public OpenApiImportResult execute(Long projectId, Environment environment, byte[] bytes,
                                       String specHash, OpenApiSpecParser.Options options,
                                       Instant expiresAt, String conflictStrategy,
                                       List<String> include, String sourceName) {
        ProductionGuard.requireMockAllowed(environment, "从 OpenAPI 导入");
        String strategy = conflictStrategy == null ? "skip" : conflictStrategy.trim().toLowerCase(Locale.ROOT);
        if (!"skip".equals(strategy) && !"overwrite".equals(strategy)) {
            throw new ImportException(HttpStatus.BAD_REQUEST, "INVALID_CONFLICT_STRATEGY",
                    "conflictStrategy 只能是 skip 或 overwrite", List.of());
        }
        if (specHash == null || specHash.isBlank()) {
            throw ImportException.validation("缺少 specHash，请先预览后再导入",
                    List.of(new ImportError("specHash", null, "specHash", "需要预览时返回的 specHash")));
        }
        String actualHash = sha256(bytes);
        if (!actualHash.equalsIgnoreCase(specHash.trim())) {
            throw new ImportException(HttpStatus.CONFLICT, "SPEC_HASH_MISMATCH",
                    "文档内容与预览时不一致（specHash 不匹配），请重新预览后再导入", List.of());
        }
        if (include == null || include.isEmpty()) {
            throw ImportException.validation("没有勾选任何规则",
                    List.of(new ImportError("include", null, "include", "请至少选择一条规则")));
        }

        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(parseDocument(bytes), options);
        List<PreviewRow> rows = classify(parsed, environment);
        Set<String> selected = new HashSet<>(include);
        String summary = "从 OpenAPI 导入" + (sourceName == null || sourceName.isBlank() ? "" : "：" + sourceName);

        int created = 0;
        int updated = 0;
        int skipped = 0;
        int unsupported = 0;
        List<String> notes = new ArrayList<>();
        Map<String, Long> touched = new LinkedHashMap<>();

        for (PreviewRow row : rows) {
            if (!selected.contains(row.operation().key())) {
                continue;
            }
            if ("unsupported".equals(row.status())) {
                unsupported++;
                continue;
            }
            if ("unchanged".equals(row.status())) {
                skipped++;
                continue;
            }
            if ("conflict".equals(row.status()) && "skip".equals(strategy)) {
                skipped++;
                continue;
            }
            HttpRuleRequest request = withTarget(row.rule(), environment.getId(), expiresAt);
            try {
                if ("conflict".equals(row.status())) {
                    Long ruleId = touched.get(row.identity());
                    if (ruleId == null) {
                        ruleId = row.existingRuleId();
                    }
                    if (ruleId != null) {
                        ruleService.update(ruleId, request, true, summary);
                        updated++;
                        touched.put(row.identity(), ruleId);
                        continue;
                    }
                    // A conflict without a live rule id can only be a race; fall through to create
                    // so the import neither fails silently nor writes outside HttpRuleService.
                }
                HttpMockRule createdRule = ruleService.create(projectId, request, true, summary);
                created++;
                touched.put(row.identity(), createdRule.getId());
            } catch (ConflictException | IllegalArgumentException e) {
                String message = e.getMessage() == null ? "规则写入失败" : e.getMessage();
                throw new ImportException(HttpStatus.BAD_REQUEST, "IMPORT_WRITE_FAILED",
                        "写入规则失败（" + row.operation().key() + "）：" + message,
                        List.of(new ImportError(row.operation().key(), row.operation().name(),
                                null, message)));
            }
        }
        notes.add("冲突策略：" + ("overwrite".equals(strategy) ? "覆盖" : "跳过"));
        notes.add("文档操作数：" + parsed.totalOperations());
        return new OpenApiImportResult(created, updated, skipped, unsupported, List.of(), notes);
    }

    // ------------------------------------------------------------------ classification

    /**
     * One classified document operation. {@code conflictKind} refines the {@code conflict}
     * status for callers that must not treat every conflict alike: {@code batch-duplicate}
     * (same identity twice inside the document), {@code foreign} (an existing rule owned by
     * another actor) and {@code drift} (same-owner rule whose content differs). Package-private
     * so {@link OpenApiContractSyncService} can reuse the exact classification the wizard shows.
     */
    record PreviewRow(
            OpenApiSpecParser.ParsedOperation operation,
            HttpRuleRequest rule,
            String status,
            String reason,
            Long existingRuleId,
            String identity,
            String conflictKind
    ) {
    }

    List<PreviewRow> classify(OpenApiSpecParser.ParsedSpec parsed, Environment environment) {
        List<HttpMockRule> existing = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        environment.getProjectId(), environment.getId());
        Map<String, List<HttpMockRule>> byIdentity = new LinkedHashMap<>();
        for (HttpMockRule rule : existing) {
            byIdentity.computeIfAbsent(identityOf(rule), key -> new ArrayList<>()).add(rule);
        }
        String actor = AuditSupport.currentActor();
        Set<String> seenInBatch = new HashSet<>();
        List<PreviewRow> rows = new ArrayList<>();
        for (OpenApiSpecParser.ParsedOperation operation : parsed.operations()) {
            if (!"new".equals(operation.status()) || operation.rule() == null) {
                rows.add(new PreviewRow(operation, operation.rule(), "unsupported",
                        operation.reason(), null, null, null));
                continue;
            }
            String identity = identityOf(operation.rule());
            if (!seenInBatch.add(identity)) {
                rows.add(new PreviewRow(operation, operation.rule(), "conflict",
                        "本批次内重复（同一 method+path+targetHost），后出现的条目会被跳过或覆盖", null,
                        identity, "batch-duplicate"));
                continue;
            }
            List<HttpMockRule> matches = byIdentity.getOrDefault(identity, List.of());
            if (matches.isEmpty()) {
                rows.add(new PreviewRow(operation, operation.rule(), "new", "", null, identity, null));
                continue;
            }
            HttpMockRule other = matches.stream()
                    .filter(rule -> !actor.equals(ownerOf(rule)))
                    .findFirst().orElse(null);
            if (other != null) {
                rows.add(new PreviewRow(operation, operation.rule(), "conflict",
                        "已存在他人创建的相同规则（#" + other.getId() + "，"
                                + ownerOf(other) + "），覆盖会改写对方规则", other.getId(), identity,
                        "foreign"));
                continue;
            }
            HttpMockRule sameOwner = matches.get(0);
            if (sameContent(sameOwner, operation.rule())) {
                rows.add(new PreviewRow(operation, operation.rule(), "unchanged",
                        "已存在内容一致的规则（#" + sameOwner.getId() + "），无需重复导入",
                        sameOwner.getId(), identity, null));
            } else {
                rows.add(new PreviewRow(operation, operation.rule(), "conflict",
                        "已存在相同身份规则（#" + sameOwner.getId() + "），选择覆盖会更新该规则",
                        sameOwner.getId(), identity, "drift"));
            }
        }
        return rows;
    }

    private OpenApiImportPreview toPreview(String hash, OpenApiSpecParser.ParsedSpec parsed,
                                           List<PreviewRow> rows, Environment environment,
                                           Instant expiresAt) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("new", 0);
        counts.put("conflict", 0);
        counts.put("unchanged", 0);
        counts.put("unsupported", 0);
        List<OpenApiImportPreview.Row> output = new ArrayList<>();
        for (PreviewRow row : rows) {
            counts.merge(row.status(), 1, Integer::sum);
            OpenApiSpecParser.ParsedOperation operation = row.operation();
            HttpRuleRequest rule = row.rule() == null
                    ? null : withTarget(row.rule(), environment.getId(), expiresAt);
            output.add(new OpenApiImportPreview.Row(
                    operation.key(), operation.method(), operation.path(), operation.name(),
                    row.status(), row.reason(),
                    rule == null ? null : rule.statusCode(),
                    rule == null ? null : rule.contentType(),
                    operation.sampleSource(), operation.notes(), operation.sampleTruncated(),
                    rule));
        }
        return new OpenApiImportPreview(hash, parsed.specVersion(), parsed.basePath(),
                parsed.totalOperations(), counts, parsed.warnings(), output);
    }

    // ------------------------------------------------------------------ helpers

    HttpRuleRequest withTarget(HttpRuleRequest rule, Long environmentId, Instant expiresAt) {
        if (!Objects.equals(rule.environmentId(), environmentId)
                || !Objects.equals(rule.expiresAt(), expiresAt)) {
            return new HttpRuleRequest(
                    rule.name(), rule.path(), rule.method(),
                    rule.matchHeaders(), rule.matchQuery(),
                    rule.bodyMatchType(), rule.bodyMatchValue(),
                    rule.statusCode(), rule.contentType(), rule.responseBody(),
                    rule.responseHeaders(), rule.delayMs(), rule.priority(), rule.enabled(),
                    environmentId, expiresAt, expiresAt == null,
                    rule.sourceIps(), rule.targetHost(), rule.matchBody(), rule.responseSequence(),
                    // matchConditions already live inside the parsed rule; the fault must survive the
                    // environment/expiry rewrite too, otherwise an imported 超时 rule would quietly
                    // become a normal one.
                    rule.matchConditions(), rule.faultInjection());
        }
        return rule;
    }

    JsonNode parseDocument(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw ImportException.validation("导入文件为空",
                    List.of(new ImportError("file", null, "file", "请选择 OpenAPI/Swagger 文档")));
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        String trimmed = text.stripLeading();
        boolean json = trimmed.startsWith("{");
        try {
            JsonNode document = json ? JSON.readTree(bytes) : YAML.readTree(bytes);
            return convertIfPostman(document);
        } catch (ImportException e) {
            throw e;
        } catch (Exception first) {
            if (json) {
                try {
                    return convertIfPostman(YAML.readTree(bytes));
                } catch (Exception ignored) {
                    // Report the JSON error below; it is the more actionable one.
                }
            }
            String detail = first.getMessage() == null ? first.getClass().getSimpleName()
                    : first.getMessage().replaceAll("\\s+", " ").trim();
            if (detail.length() > MAX_MESSAGE_LENGTH) {
                detail = detail.substring(0, MAX_MESSAGE_LENGTH) + "…";
            }
            throw ImportException.validation("文档解析失败：" + detail,
                    List.of(new ImportError("file", null, "file", "无法按 JSON/YAML 解析：" + detail)));
        }
    }

    private JsonNode convertIfPostman(JsonNode document) {
        return PostmanCollectionConverter.isPostmanCollection(document)
                ? PostmanCollectionConverter.toOpenApi(document) : document;
    }

    private String identityOf(HttpMockRule rule) {
        return identityOf(rule.getMethod(), rule.getPath(), rule.getTargetHost());
    }

    private String identityOf(HttpRuleRequest rule) {
        return identityOf(rule.method(), rule.path(), rule.targetHost());
    }

    private String identityOf(String method, String path, String targetHost) {
        String normalizedPath = path == null ? "" : path.trim();
        if (normalizedPath.length() > 1 && normalizedPath.endsWith("/")) {
            normalizedPath = normalizedPath.substring(0, normalizedPath.length() - 1);
        }
        String host = targetHost == null || targetHost.isBlank()
                ? "" : targetHost.trim().toLowerCase(Locale.ROOT);
        return (method == null ? "" : method.trim().toUpperCase(Locale.ROOT))
                + " " + normalizedPath + " @" + host;
    }

    private String ownerOf(HttpMockRule rule) {
        return rule.getCreatedBy() == null || rule.getCreatedBy().isBlank()
                ? AuditSupport.LOCAL_ACTOR : rule.getCreatedBy();
    }

    /**
     * Whether overwriting the existing rule with the generated draft would change nothing.
     * Name, priority, delay, enabled and expiry are intentionally ignored: the importer does
     * not manage them.
     */
    private boolean sameContent(HttpMockRule existing, HttpRuleRequest draft) {
        if (!Objects.equals(existing.getMethod(), draft.method())) {
            return false;
        }
        if (!Objects.equals(existing.getPath(), draft.path())) {
            return false;
        }
        if (!Objects.equals(trimToNull(existing.getTargetHost()), trimToNull(draft.targetHost()))) {
            return false;
        }
        if (existing.getStatusCode() != (draft.statusCode() == null ? 200 : draft.statusCode())) {
            return false;
        }
        String contentType = draft.contentType() == null || draft.contentType().isBlank()
                ? "application/json" : draft.contentType();
        if (!Objects.equals(existing.getContentType(), contentType)) {
            return false;
        }
        String body = draft.responseBody() == null ? "" : draft.responseBody();
        if (!Objects.equals(existing.getResponseBody() == null ? "" : existing.getResponseBody(), body)) {
            return false;
        }
        if (!jsonSupport.readStringMap(existing.getMatchHeaders())
                .equals(draft.matchHeaders() == null ? Map.of() : draft.matchHeaders())) {
            return false;
        }
        if (!jsonSupport.readStringMap(existing.getMatchQuery())
                .equals(draft.matchQuery() == null ? Map.of() : draft.matchQuery())) {
            return false;
        }
        if (!Objects.equals(existing.getBodyMatchType() == null ? "NONE" : existing.getBodyMatchType(),
                draft.bodyMatchType() == null ? "NONE" : draft.bodyMatchType())) {
            return false;
        }
        if (!Objects.equals(trimToNull(existing.getBodyMatchValue()), trimToNull(draft.bodyMatchValue()))) {
            return false;
        }
        Map<String, List<String>> existingHeaders = existing.getResponseHeaders() == null
                ? Map.of() : existing.getResponseHeaders();
        Map<String, List<String>> draftHeaders = draft.responseHeaders() == null
                ? Map.of() : draft.responseHeaders();
        return existingHeaders.equals(draftHeaders)
                && Objects.equals(existing.getResponseSequence(), draft.responseSequence());
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte value : hash) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
