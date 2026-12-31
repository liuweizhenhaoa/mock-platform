package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.OpenApiContractSnapshot;
import com.example.mockplatform.repository.OpenApiContractSnapshotRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 契约漂移主动提示（R35）：契约同步成功后保存最新契约快照，之后无需重新上传文档即可随时
 * 对比「快照契约 vs 当前环境规则」，发现契约有但规则缺失（missing）、契约响应与规则内容不一致
 * （drift）、文档外的启用规则（extra）。只读，不改任何规则。
 */
@Service
public class OpenApiContractDriftService {

    private static final int ITEM_LIMIT = 50;

    private final OpenApiContractSnapshotRepository snapshotRepository;
    private final OpenApiImportService importService;
    private final HttpRuleService ruleService;

    public OpenApiContractDriftService(OpenApiContractSnapshotRepository snapshotRepository,
                                       OpenApiImportService importService,
                                       HttpRuleService ruleService) {
        this.snapshotRepository = snapshotRepository;
        this.importService = importService;
        this.ruleService = ruleService;
    }

    /** 契约同步成功后保存（替换）快照；同步失败时不会走到这里，快照始终对应最近一次成功同步。 */
    @Transactional
    public void saveSnapshot(Environment environment, byte[] bytes, String sourceName, int operationCount,
                             String actor) {
        OpenApiContractSnapshot snapshot = snapshotRepository
                .findByProjectIdAndEnvironmentId(environment.getProjectId(), environment.getId())
                .orElseGet(OpenApiContractSnapshot::new);
        if (snapshot.getId() == null) {
            snapshot.setProjectId(environment.getProjectId());
            snapshot.setEnvironmentId(environment.getId());
        }
        snapshot.setContent(new String(bytes, StandardCharsets.UTF_8));
        snapshot.setChecksum(DigestUtils.md5DigestAsHex(bytes));
        snapshot.setSourceName(sourceName);
        snapshot.setOperationCount(operationCount);
        snapshot.setUploadedBy(actor);
        snapshot.setUploadedAt(Instant.now());
        snapshotRepository.save(snapshot);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> status(Environment environment) {
        OpenApiContractSnapshot snapshot = snapshotRepository
                .findByProjectIdAndEnvironmentId(environment.getProjectId(), environment.getId())
                .orElse(null);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("environment", environment.getCode());
        if (snapshot == null) {
            result.put("hasSnapshot", false);
            result.put("message", "该环境还没有契约快照：先在「导入 / 契约同步」成功同步一次 OpenAPI/Swagger 文档，"
                    + "之后这里就能随时对比契约与当前规则。");
            return result;
        }

        byte[] bytes = snapshot.getContent().getBytes(StandardCharsets.UTF_8);
        com.example.mockplatform.dto.OpenApiImportPreview preview = importService.preview(
                environment, bytes, new OpenApiSpecParser.Options(false, false, false), null);

        List<HttpMockRule> rules = ruleService.list(environment.getProjectId(), environment.getCode());
        Map<String, HttpMockRule> byIdentity = new LinkedHashMap<>();
        for (HttpMockRule rule : rules) {
            byIdentity.putIfAbsent(identityOf(rule), rule);
        }

        List<Map<String, Object>> missing = new ArrayList<>();
        List<Map<String, Object>> drift = new ArrayList<>();
        List<Map<String, Object>> ok = new ArrayList<>();
        List<Map<String, Object>> unsupported = new ArrayList<>();
        for (com.example.mockplatform.dto.OpenApiImportPreview.Row row : preview.rows()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", row.key());
            item.put("method", row.method());
            item.put("path", row.path());
            item.put("name", row.name());
            item.put("reason", row.reason());
            switch (row.status() == null ? "" : row.status()) {
                case "new" -> {
                    item.put("ruleId", null);
                    missing.add(item);
                }
                case "unchanged" -> {
                    HttpMockRule matched = byIdentity.get(identityOf(row.method(), row.path(),
                            row.rule() == null ? null : row.rule().targetHost()));
                    item.put("ruleId", matched == null ? null : matched.getId());
                    ok.add(item);
                }
                case "conflict" -> {
                    HttpMockRule matched = byIdentity.get(identityOf(row.method(), row.path(),
                            row.rule() == null ? null : row.rule().targetHost()));
                    item.put("ruleId", matched == null ? null : matched.getId());
                    drift.add(item);
                }
                default -> unsupported.add(item);
            }
        }

        List<Map<String, Object>> extras = new ArrayList<>();
        List<OpenApiSpecParser.ParsedOperation> draftable = preview.rows().stream()
                .filter(row -> row.rule() != null)
                .map(row -> new OpenApiSpecParser.ParsedOperation(row.key(), row.method(), row.path(),
                        row.name(), "new", null, null, null, false, row.rule()))
                .toList();
        for (HttpMockRule rule : rules) {
            if (!rule.isEnabled()) {
                continue;
            }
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
            extras.add(extra);
            if (extras.size() >= ITEM_LIMIT) {
                break;
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("contractOperations", preview.totalOperations());
        summary.put("missing", missing.size());
        summary.put("drift", drift.size());
        summary.put("ok", ok.size());
        summary.put("unsupported", unsupported.size());
        summary.put("extra", rules.stream().filter(HttpMockRule::isEnabled).count() == 0 ? 0 : countExtrasAll(rules, draftable));
        summary.put("clean", missing.isEmpty() && drift.isEmpty() && extras.isEmpty());

        Map<String, Object> snapshotView = new LinkedHashMap<>();
        snapshotView.put("uploadedAt", snapshot.getUploadedAt().toString());
        snapshotView.put("uploadedBy", snapshot.getUploadedBy());
        snapshotView.put("sourceName", snapshot.getSourceName());
        snapshotView.put("checksum", snapshot.getChecksum());
        snapshotView.put("operationCount", snapshot.getOperationCount());

        result.put("hasSnapshot", true);
        result.put("snapshot", snapshotView);
        result.put("summary", summary);
        result.put("missing", missing);
        result.put("drift", drift);
        result.put("okCount", ok.size());
        result.put("unsupported", unsupported);
        result.put("extra", extras);
        result.put("checkedAt", Instant.now().toString());
        return result;
    }

    private int countExtrasAll(List<HttpMockRule> rules,
                               List<OpenApiSpecParser.ParsedOperation> draftable) {
        int count = 0;
        for (HttpMockRule rule : rules) {
            if (!rule.isEnabled()) {
                continue;
            }
            boolean claimed = draftable.stream().anyMatch(operation ->
                    OpenApiCoverageService.methodMatches(rule, operation.method())
                            && OpenApiCoverageService.pathCovers(rule.getPath(), operation.path()));
            if (!claimed) {
                count++;
            }
        }
        return count;
    }

    private String identityOf(HttpMockRule rule) {
        return identityOf(rule.getMethod(), rule.getPath(), rule.getTargetHost());
    }

    private String identityOf(HttpRuleRequest rule) {
        return identityOf(rule.method(), rule.path(), rule.targetHost());
    }

    /** 与 OpenApiImportService.identityOf 相同的规范化拼法（trim / 尾斜杠 / 大小写）。 */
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

}
