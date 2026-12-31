package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One-click contract sync: turns an OpenAPI coverage report into actions.
 *
 * <p>Three scoped writes, each independently opt-in: {@code createMissing} adds a rule for every
 * operation the environment cannot match at all (same pattern-coverage notion the coverage rows
 * use, so a wildcard rule already covering an operation never gets a duplicate); {@code
 * updateChanged} overwrites only the content-drifted same-owner rule of an exact identity;
 * {@code disableExtra} disables (never deletes) active rules that no document operation covers.
 * Foreign-owner rules and disabled/expired-only or stale coverage are always reported as
 * {@code pendingReview} instead of being touched. Rules are written exclusively through
 * {@link HttpRuleService} so version history, activity audit and the production guard keep
 * applying, and the whole sync runs in one transaction: a failed write rolls the batch back.</p>
 */
@Service
public class OpenApiContractSyncService {

    private final OpenApiImportService importService;
    private final HttpRuleService ruleService;
    private final OpenApiContractDriftService driftService;

    public OpenApiContractSyncService(OpenApiImportService importService, HttpRuleService ruleService,
                                      OpenApiContractDriftService driftService) {
        this.importService = importService;
        this.ruleService = ruleService;
        this.driftService = driftService;
    }

    @Transactional
    public Map<String, Object> sync(Environment environment, byte[] bytes, boolean createMissing,
                                    boolean updateChanged, boolean disableExtra, String sourceName) {
        if (!createMissing && !updateChanged && !disableExtra) {
            throw ImportException.validation("没有勾选任何同步动作",
                    List.of(new ImportError("options", null, "options",
                            "至少选择补缺失规则、覆盖响应漂移或停用文档外规则之一")));
        }
        ProductionGuard.requireMockAllowed(environment, "契约同步");
        // Same as-written parsing as the coverage report, so "missing" here means exactly the
        // rows the user just saw as missing.
        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(
                importService.parseDocument(bytes),
                new OpenApiSpecParser.Options(false, false, false));
        List<OpenApiImportService.PreviewRow> rows = importService.classify(parsed, environment);
        List<HttpMockRule> rules = ruleService.list(environment.getProjectId(), environment.getCode());
        Instant now = Instant.now();
        String summary = "契约同步" + (sourceName == null || sourceName.isBlank() ? "" : "：" + sourceName);

        List<Map<String, Object>> created = new ArrayList<>();
        List<Map<String, Object>> updated = new ArrayList<>();
        List<Map<String, Object>> disabled = new ArrayList<>();
        List<Map<String, Object>> pendingReview = new ArrayList<>();
        int covered = 0;
        int unsupported = 0;
        int skippedMissing = 0;
        int batchDuplicates = 0;

        for (OpenApiImportService.PreviewRow row : rows) {
            OpenApiSpecParser.ParsedOperation operation = row.operation();
            if ("unsupported".equals(row.status())) {
                unsupported++;
                continue;
            }
            if ("batch-duplicate".equals(row.conflictKind())) {
                batchDuplicates++;
                continue;
            }
            boolean strictDrift = "drift".equals(row.conflictKind());
            List<HttpMockRule> matches = rules.stream()
                    .filter(rule -> OpenApiCoverageService.methodMatches(rule, operation.method()))
                    .filter(rule -> OpenApiCoverageService.pathCovers(rule.getPath(), operation.path()))
                    .toList();
            if (!matches.isEmpty()) {
                // An exact-identity rule (drift or foreign) always pattern-matches itself, so this
                // branch covers every strict conflict too; only the remaining case is "missing".
                boolean anyActive = matches.stream().anyMatch(rule -> active(rule, now));
                if ("foreign".equals(row.conflictKind())) {
                    pendingReview.add(reviewItem(operation, "foreign-rule", row.reason(),
                            row.existingRuleId() != null ? row.existingRuleId() : firstId(matches)));
                } else if (strictDrift) {
                    if (!anyActive) {
                        // The drifted rule itself is disabled/expired: reviving is a human call.
                        pendingReview.add(reviewItem(operation, "stale-rule",
                                "相同身份规则已禁用或过期且内容与文档不一致，需要先人工恢复", row.existingRuleId()));
                    } else if (!updateChanged) {
                        pendingReview.add(reviewItem(operation, "drift",
                                "文档响应与现有规则内容不一致，未勾选「覆盖响应漂移」", row.existingRuleId()));
                    } else {
                        try {
                            HttpMockRule target = ruleService.update(row.existingRuleId(),
                                    importService.withTarget(row.rule(), environment.getId(), null),
                                    true, summary);
                            updated.add(ruleRef(target, operation));
                        } catch (ConflictException | IllegalArgumentException e) {
                            throw writeFailed(operation, e);
                        }
                    }
                } else if (anyActive) {
                    covered++;
                } else {
                    // Only disabled or expired rules can serve this operation. Reviving them is a
                    // human call: keep it in pendingReview, never auto-enable.
                    boolean anyEnabled = matches.stream().anyMatch(HttpMockRule::isEnabled);
                    pendingReview.add(reviewItem(operation, "stale-rule",
                            anyEnabled ? "只有已过期规则可命中，需要人工延长有效期后再启用"
                                    : "只有已禁用规则可命中，需要人工确认后再启用",
                            firstId(matches)));
                }
                continue;
            }
            // Nothing matches this operation: the coverage report shows it as missing.
            if (!createMissing) {
                skippedMissing++;
                continue;
            }
            try {
                HttpMockRule newRule = ruleService.create(environment.getProjectId(),
                        importService.withTarget(row.rule(), environment.getId(), null), true, summary);
                created.add(ruleRef(newRule, operation));
            } catch (ConflictException | IllegalArgumentException e) {
                throw writeFailed(operation, e);
            }
        }

        // Document-extra rules, computed with the exact filter the coverage rows use
        // (parser-producible operations only), so the numbers reconcile with the report.
        List<OpenApiSpecParser.ParsedOperation> draftable = parsed.operations().stream()
                .filter(operation -> "new".equals(operation.status()) && operation.rule() != null)
                .toList();
        List<Map<String, Object>> extras = new ArrayList<>();
        for (HttpMockRule rule : rules) {
            boolean claimed = draftable.stream().anyMatch(operation ->
                    OpenApiCoverageService.methodMatches(rule, operation.method())
                            && OpenApiCoverageService.pathCovers(rule.getPath(), operation.path()));
            if (claimed) {
                continue;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("ruleId", rule.getId());
            extra.put("ruleName", rule.getName());
            extra.put("method", rule.getMethod());
            extra.put("path", rule.getPath());
            extra.put("enabled", rule.isEnabled());
            extras.add(extra);
            if (disableExtra && rule.isEnabled()) {
                // Disable, never delete: the rule stays one click away from being revived.
                ruleService.setState(rule.getId(), false, rule.getExpiresAt(), summary);
                disabled.add(extra);
            }
        }

        int remainingExtras = 0;
        for (Map<String, Object> extra : extras) {
            if (Boolean.TRUE.equals(extra.get("enabled"))) {
                remainingExtras++;
            }
        }
        remainingExtras -= disabled.size();

        Map<String, Object> options = new LinkedHashMap<>();
        options.put("createMissing", createMissing);
        options.put("updateChanged", updateChanged);
        options.put("disableExtra", disableExtra);

        Map<String, Object> summaryMap = new LinkedHashMap<>();
        summaryMap.put("operations", parsed.operations().size());
        summaryMap.put("created", created.size());
        summaryMap.put("updated", updated.size());
        summaryMap.put("disabled", disabled.size());
        summaryMap.put("covered", covered);
        summaryMap.put("unsupported", unsupported);
        summaryMap.put("skippedMissing", skippedMissing);
        summaryMap.put("batchDuplicates", batchDuplicates);
        summaryMap.put("pendingReview", pendingReview.size());
        summaryMap.put("extraRules", extras.size());

        List<String> notes = new ArrayList<>();
        notes.add("文档操作数：" + parsed.totalOperations());
        notes.add("他人创建的规则与仅禁用/仅过期的匹配不会被自动改写，见「待人工复核」");
        if (remainingExtras > 0) {
            notes.add("仍有 " + remainingExtras + " 条文档外规则处于启用状态（未勾选停用或本次刚停用其余项）");
        }
        if (disabled.size() > 0) {
            notes.add("已停用 " + disabled.size() + " 条文档外规则，可在规则列表一键重新启用");
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", now.toString());
        result.put("environment", environment.getCode());
        result.put("specVersion", parsed.specVersion());
        result.put("basePath", parsed.basePath());
        result.put("options", options);
        result.put("summary", summaryMap);
        result.put("created", created);
        result.put("updated", updated);
        result.put("disabled", disabled);
        result.put("pendingReview", pendingReview);
        result.put("notes", notes);

        // R35：同步成功后保存契约快照，供「契约漂移主动提示」随时复查。
        driftService.saveSnapshot(environment, bytes, sourceName, parsed.operations().size(),
                com.example.mockplatform.security.AuditSupport.currentActor());
        return result;
    }

    private boolean active(HttpMockRule rule, Instant now) {
        return rule.isEnabled() && (rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now));
    }

    private Long firstId(List<HttpMockRule> matches) {
        return matches.isEmpty() ? null : matches.get(0).getId();
    }

    private Map<String, Object> ruleRef(HttpMockRule rule, OpenApiSpecParser.ParsedOperation operation) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("ruleId", rule.getId());
        ref.put("key", operation.key());
        ref.put("method", rule.getMethod());
        ref.put("path", rule.getPath());
        ref.put("name", rule.getName());
        return ref;
    }

    private Map<String, Object> reviewItem(OpenApiSpecParser.ParsedOperation operation, String type,
                                           String reason, Long ruleId) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", operation.key());
        item.put("method", operation.method());
        item.put("path", operation.path());
        item.put("name", operation.name());
        item.put("type", type);
        item.put("reason", reason);
        if (ruleId != null) {
            // Global Jackson drops nulls; the frontend treats a missing ruleId as "no rule yet".
            item.put("ruleId", ruleId);
        }
        return item;
    }

    private ImportException writeFailed(OpenApiSpecParser.ParsedOperation operation, Exception e) {
        String message = e.getMessage() == null ? "规则写入失败" : e.getMessage();
        return new ImportException(HttpStatus.BAD_REQUEST, "SYNC_WRITE_FAILED",
                "同步写入失败（" + operation.key() + "）：" + message,
                List.of(new ImportError(operation.key(), operation.name(), null, message)));
    }
}
