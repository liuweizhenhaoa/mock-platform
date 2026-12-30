package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Compares an uploaded OpenAPI document with the rules of one environment. Read-only: the
 * document is parsed, never stored, and no rule is touched.
 */
@Service
public class OpenApiCoverageService {

    private final OpenApiImportService importService;
    private final HttpRuleService ruleService;

    public OpenApiCoverageService(OpenApiImportService importService, HttpRuleService ruleService) {
        this.importService = importService;
        this.ruleService = ruleService;
    }

    public Map<String, Object> coverage(Environment environment, byte[] bytes) {
        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(
                importService.parseDocument(bytes),
                // Coverage compares the document as written. Users who stripped a base path during
                // import should upload the stripped document, otherwise the rows naturally differ.
                new OpenApiSpecParser.Options(false, false, false));
        List<HttpMockRule> rules = ruleService.list(
                environment.getProjectId(), environment.getCode());
        Instant now = Instant.now();

        List<Map<String, Object>> rows = new ArrayList<>();
        int covered = 0;
        int missing = 0;
        int disabled = 0;
        int expired = 0;
        int unsupported = 0;
        List<String> warnings = new ArrayList<>(parsed.warnings());

        for (OpenApiSpecParser.ParsedOperation operation : parsed.operations()) {
            if (!"new".equals(operation.status()) || operation.rule() == null) {
                unsupported++;
                Map<String, Object> row = row(operation.method(), operation.path(), operation.name(),
                        "unsupported", operation.reason(), List.of());
                rows.add(row);
                continue;
            }
            List<HttpMockRule> matches = rules.stream()
                    .filter(rule -> methodMatches(rule, operation.method()))
                    .filter(rule -> pathCovers(rule.getPath(), operation.path()))
                    .toList();
            List<Map<String, Object>> ruleRefs = refs(matches, now);
            String status;
            String reason;
            if (matches.stream().anyMatch(rule -> active(rule, now))) {
                status = "covered";
                reason = "已有生效规则可命中";
            } else if (matches.stream().anyMatch(rule -> expired(rule, now))) {
                status = "expired";
                reason = "只有已过期规则，调用会 404";
            } else if (!matches.isEmpty()) {
                status = "disabled";
                reason = "只有已禁用规则，调用会 404";
            } else {
                status = "missing";
                reason = "该环境没有匹配此方法+路径的规则";
            }
            switch (status) {
                case "covered" -> covered++;
                case "expired" -> expired++;
                case "disabled" -> disabled++;
                default -> missing++;
            }
            rows.add(row(operation.method(), operation.path(), operation.name(), status, reason, ruleRefs));
        }

        List<Map<String, Object>> extraRules = new ArrayList<>();
        for (HttpMockRule rule : rules) {
            boolean matched = parsed.operations().stream()
                    .filter(operation -> "new".equals(operation.status()) && operation.rule() != null)
                    .anyMatch(operation -> methodMatches(rule, operation.method())
                            && pathCovers(rule.getPath(), operation.path()));
            if (matched) {
                continue;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("ruleId", rule.getId());
            extra.put("ruleName", rule.getName());
            extra.put("method", rule.getMethod());
            extra.put("path", rule.getPath());
            extra.put("enabled", rule.isEnabled());
            extra.put("expired", expired(rule, now));
            extraRules.add(extra);
        }
        if (rules.isEmpty()) {
            warnings.add("当前环境没有任何 HTTP 规则，覆盖率必然是 0");
        }
        if (extraRules.size() > 0) {
            warnings.add("有 " + extraRules.size() + " 条规则不在文档中（可能是本地补充或临时规则）");
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("operations", parsed.operations().size());
        summary.put("covered", covered);
        summary.put("missing", missing);
        summary.put("disabled", disabled);
        summary.put("expired", expired);
        summary.put("unsupported", unsupported);
        summary.put("extraRules", extraRules.size());
        summary.put("coveragePercent", parsed.operations().isEmpty() ? 0
                : Math.round(covered * 1000.0 / parsed.operations().size()) / 10.0);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", now.toString());
        result.put("environment", environment.getCode());
        result.put("specVersion", parsed.specVersion());
        result.put("basePath", parsed.basePath());
        result.put("summary", summary);
        result.put("rows", rows);
        result.put("extraRules", extraRules);
        result.put("warnings", warnings);
        return result;
    }

    private Map<String, Object> row(String method, String path, String name, String status,
                                    String reason, List<Map<String, Object>> matchedRules) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("key", method + " " + path);
        row.put("method", method);
        row.put("path", path);
        row.put("name", name);
        row.put("status", status);
        row.put("reason", reason);
        row.put("matchedRules", matchedRules);
        return row;
    }

    private List<Map<String, Object>> refs(List<HttpMockRule> rules, Instant now) {
        List<Map<String, Object>> refs = new ArrayList<>();
        for (HttpMockRule rule : rules) {
            Map<String, Object> ref = new LinkedHashMap<>();
            ref.put("ruleId", rule.getId());
            ref.put("ruleName", rule.getName());
            ref.put("enabled", rule.isEnabled());
            ref.put("expired", expired(rule, now));
            ref.put("priority", rule.getPriority());
            refs.add(ref);
        }
        return refs;
    }

    private boolean active(HttpMockRule rule, Instant now) {
        return rule.isEnabled() && !expired(rule, now);
    }

    private boolean expired(HttpMockRule rule, Instant now) {
        return rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now);
    }

    /** Shared with {@link OpenApiContractSyncService} so both read "covered" identically. */
    static boolean methodMatches(HttpMockRule rule, String method) {
        if (rule.getMethod() == null || "ANY".equalsIgnoreCase(rule.getMethod())) {
            return true;
        }
        return rule.getMethod().equalsIgnoreCase(method);
    }

    /** Whether a rule path pattern can serve a concrete (possibly templated) spec path. */
    static boolean pathCovers(String rulePath, String specPath) {
        if (rulePath == null || specPath == null) {
            return false;
        }
        String[] rule = normalize(rulePath).split("/", -1);
        String[] spec = normalize(specPath).split("/", -1);
        return segmentCovers(rule, 0, spec, 0);
    }

    private static boolean segmentCovers(String[] rule, int ri, String[] spec, int si) {
        if (ri == rule.length) {
            return si == spec.length;
        }
        String segment = rule[ri];
        if ("**".equals(segment)) {
            for (int skip = si; skip <= spec.length; skip++) {
                if (segmentCovers(rule, ri + 1, spec, skip)) {
                    return true;
                }
            }
            return false;
        }
        if (si >= spec.length) {
            return false;
        }
        boolean match = "*".equals(segment)
                || (segment.startsWith("{") && segment.endsWith("}"))
                || segment.equals(spec[si]);
        return match && segmentCovers(rule, ri + 1, spec, si + 1);
    }

    private static String normalize(String path) {
        String value = path.trim();
        if (value.isEmpty() || "/".equals(value)) {
            return "";
        }
        value = value.replaceAll("/{2,}", "/");
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.length() > 1 && value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
