package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Read-only comparison between an uploaded OpenAPI document and the response bodies of the HTTP
 * rules that can serve it. Nothing is stored or changed; the report is a developer aid.
 */
@Service
public class OpenApiResponseContractService {

    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final int MAX_ISSUES = 1000;
    private static final Set<String> METHODS =
            Set.of("get", "post", "put", "delete", "patch", "head", "options");

    private final OpenApiImportService importService;
    private final HttpRuleService ruleService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public OpenApiResponseContractService(OpenApiImportService importService,
                                          HttpRuleService ruleService) {
        this.importService = importService;
        this.ruleService = ruleService;
    }

    public Map<String, Object> validate(Environment environment, byte[] bytes) {
        JsonNode document = importService.parseDocument(bytes);
        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(
                document, new OpenApiSpecParser.Options(false, false, false));
        boolean v3 = document.path("openapi").asText("").trim().startsWith("3.");
        List<SpecOperation> operations = collectOperations(document, parsed.basePath());
        List<HttpMockRule> rules = ruleService.list(
                environment.getProjectId(), environment.getCode());

        Map<String, Object> summary = new LinkedHashMap<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Map<String, Object>> issueRows = new ArrayList<>();
        List<String> warnings = new ArrayList<>(parsed.warnings());
        Set<String> matchedOperations = new LinkedHashSet<>();
        Set<String> notes = new LinkedHashSet<>();
        int valid = 0;
        int invalid = 0;
        int skipped = 0;
        int unmatchedRules = 0;
        int issues = 0;

        for (HttpMockRule rule : rules) {
            SpecOperation operation = bestOperation(rule, operations);
            if (operation == null) {
                unmatchedRules++;
                continue;
            }
            matchedOperations.add(operation.key());
            Map<String, Object> row = validateRule(document, rule, operation, v3, notes);
            if (issueRows.size() < MAX_ISSUES) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rowIssues =
                        (List<Map<String, Object>>) row.get("issues");
                for (Map<String, Object> issue : rowIssues) {
                    if (issueRows.size() >= MAX_ISSUES) {
                        notes.add("问题总数超过 " + MAX_ISSUES + " 个，结果已截断");
                        break;
                    }
                    issueRows.add(issue);
                }
            }
            Object status = row.get("status");
            if ("valid".equals(status)) {
                valid++;
            } else if ("invalid".equals(status)) {
                invalid++;
                issues += ((Number) row.getOrDefault("issueCount", 0)).intValue();
            } else {
                skipped++;
            }
            rows.add(row);
        }

        int uncovered = 0;
        for (SpecOperation operation : operations) {
            if (!matchedOperations.contains(operation.key())) {
                uncovered++;
            }
        }
        if (rules.isEmpty()) {
            warnings.add("当前环境没有任何 HTTP 规则，无法进行响应契约校验");
        } else if (unmatchedRules > 0) {
            warnings.add("有 " + unmatchedRules + " 条规则没有匹配到文档中的操作，未参与校验");
        }
        if (uncovered > 0) {
            warnings.add("文档中有 " + uncovered + " 个操作没有匹配规则，未参与校验");
        }
        if (skipped > 0) {
            warnings.add("有 " + skipped + " 条规则因非 JSON、空响应体、缺少 schema 或含模板变量被跳过");
        }
        warnings.addAll(notes);

        summary.put("rules", rules.size());
        summary.put("operations", operations.size());
        summary.put("checked", valid + invalid);
        summary.put("valid", valid);
        summary.put("invalid", invalid);
        summary.put("skipped", skipped);
        summary.put("unmatchedRules", unmatchedRules);
        summary.put("uncoveredOperations", uncovered);
        summary.put("issues", issues);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", Instant.now().toString());
        result.put("environment", environment.getCode());
        result.put("specVersion", parsed.specVersion());
        result.put("basePath", parsed.basePath());
        result.put("summary", summary);
        result.put("rows", rows);
        result.put("issues", issueRows);
        result.put("warnings", warnings);
        return result;
    }

    private Map<String, Object> validateRule(JsonNode root, HttpMockRule rule,
                                             SpecOperation operation, boolean v3,
                                             Set<String> notes) {
        Map<String, Object> row = baseRow(rule, operation);
        if (!isJsonMedia(rule.getContentType())) {
            return skipped(row, "非 JSON 响应（" + safe(rule.getContentType())
                    + "），契约校验只支持 JSON");
        }
        String body = rule.getResponseBody();
        if (body == null || body.isBlank()) {
            return skipped(row, "响应体为空，没有可校验的 JSON");
        }
        if (body.getBytes(StandardCharsets.UTF_8).length > MAX_BODY_BYTES) {
            return skipped(row, "响应体超过 512KB，跳过静态校验");
        }
        if (body.contains("{{")) {
            return skipped(row, "响应体包含 {{...}} 模板变量，静态校验会误报，已跳过");
        }

        Lookup lookup = lookup(root, operation.operation(), v3, rule.getStatusCode(), notes);
        if (lookup.skip() != null) {
            return skipped(row, lookup.skip());
        }

        JsonNode value;
        try {
            value = objectMapper.readTree(body);
        } catch (Exception e) {
            Map<String, Object> issue = issueRow(rule, operation, rule.getStatusCode(),
                    "$", "json", "响应体不是合法 JSON：" + rootMessage(e));
            row.put("status", "invalid");
            row.put("message", "响应体不是合法 JSON");
            row.put("issues", List.of(issue));
            return row;
        }

        OpenApiSchemaValidator.Result result =
                OpenApiSchemaValidator.validate(root, lookup.schema(), value);
        if (result.issues().isEmpty()) {
            row.put("status", "valid");
            row.put("message", "通过 schema 校验");
            row.put("issues", List.of());
            notes.addAll(result.notes());
            return row;
        }

        List<Map<String, Object>> ruleIssues = new ArrayList<>();
        int remaining = Math.min(100, MAX_ISSUES);
        for (OpenApiSchemaValidator.Issue item : result.issues()) {
            if (remaining-- <= 0) {
                break;
            }
            ruleIssues.add(issueRow(rule, operation, rule.getStatusCode(),
                    item.field(), item.keyword(), item.message()));
        }
        row.put("status", "invalid");
        row.put("issueCount", result.issues().size());
        row.put("message", "发现 " + result.issues().size() + " 个 schema 问题");
        row.put("issues", ruleIssues);
        notes.addAll(result.notes());
        return row;
    }

    private Lookup lookup(JsonNode root, JsonNode operation, boolean v3, int statusCode,
                          Set<String> notes) {
        JsonNode responses = deref(root, operation.get("responses"), notes);
        if (responses == null || !responses.isObject() || responses.isEmpty()) {
            return Lookup.skip("文档没有定义响应");
        }
        JsonNode response = chooseResponse(responses, statusCode);
        if (response == null) {
            return Lookup.skip("文档中没有 " + statusCode + " 或 default 响应定义");
        }
        response = deref(root, response, notes);
        if (response == null || !response.isObject()) {
            return Lookup.skip("响应定义无法解析");
        }

        JsonNode schema;
        String media = null;
        if (v3) {
            JsonNode content = deref(root, response.get("content"), notes);
            if (content == null || !content.isObject() || content.isEmpty()) {
                return Lookup.skip("响应没有 content，无法取得 schema");
            }
            var fields = content.fields();
            String chosen = null;
            while (fields.hasNext()) {
                var entry = fields.next();
                if (isJsonMedia(entry.getKey())) {
                    chosen = entry.getKey();
                    if ("application/json".equals(normalizeMedia(entry.getKey()))) {
                        break;
                    }
                }
            }
            if (chosen == null) {
                return Lookup.skip("响应媒体类型不是 JSON，跳过");
            }
            media = chosen;
            JsonNode mediaNode = deref(root, content.get(chosen), notes);
            schema = mediaNode == null ? null : deref(root, mediaNode.get("schema"), notes);
        } else {
            schema = deref(root, response.get("schema"), notes);
        }
        if (schema == null || schema.isNull()) {
            return Lookup.skip("响应没有 schema，无法校验");
        }
        if (isBinarySchema(root, schema, notes)) {
            return Lookup.skip("二进制响应不在契约校验范围内");
        }
        return new Lookup(schema, media, null);
    }

    private JsonNode chooseResponse(JsonNode responses, int statusCode) {
        String code = String.valueOf(statusCode);
        JsonNode exact = responses.get(code);
        if (exact != null) {
            return exact;
        }
        String range = (statusCode / 100) + "XX";
        JsonNode ranged = responses.get(range);
        if (ranged == null) {
            ranged = responses.get(range.toLowerCase(Locale.ROOT));
        }
        if (ranged != null) {
            return ranged;
        }
        JsonNode fallback = responses.get("default");
        if (fallback != null) {
            return fallback;
        }
        if (statusCode >= 200 && statusCode < 300) {
            var fields = responses.fields();
            while (fields.hasNext()) {
                var entry = fields.next();
                if (entry.getKey().matches("2\\d\\d") && entry.getValue().isObject()) {
                    return entry.getValue();
                }
            }
        }
        return null;
    }

    private SpecOperation bestOperation(HttpMockRule rule, List<SpecOperation> operations) {
        return operations.stream()
                .filter(operation -> methodMatches(rule, operation.method()))
                .filter(operation -> OpenApiCoverageService.pathCovers(
                        rule.getPath(), operation.path()))
                .max(Comparator.comparingInt(operation -> specificity(operation.path())))
                .orElse(null);
    }

    private List<SpecOperation> collectOperations(JsonNode document, String basePath) {
        JsonNode paths = document.get("paths");
        if (paths == null || !paths.isObject()) {
            return List.of();
        }
        List<SpecOperation> result = new ArrayList<>();
        var pathFields = paths.fields();
        while (pathFields.hasNext()) {
            var pathEntry = pathFields.next();
            if (pathEntry.getKey().startsWith("x-")) {
                continue;
            }
            List<String> notes = new ArrayList<>();
            JsonNode pathItem = deref(document, pathEntry.getValue(), new LinkedHashSet<>());
            if (pathItem == null || !pathItem.isObject()) {
                continue;
            }
            String path = joinPath(basePath, pathEntry.getKey());
            for (String method : METHODS) {
                JsonNode operation = pathItem.get(method);
                if (operation == null || !operation.isObject()) {
                    continue;
                }
                String name = operation.path("operationId").asText("").trim();
                if (name.isEmpty()) {
                    name = operation.path("summary").asText("").trim();
                }
                if (name.isEmpty()) {
                    name = method.toUpperCase(Locale.ROOT) + " " + path;
                }
                result.add(new SpecOperation(method.toUpperCase(Locale.ROOT), path, name,
                        operation));
            }
        }
        return result;
    }

    private Map<String, Object> baseRow(HttpMockRule rule, SpecOperation operation) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("ruleId", rule.getId());
        row.put("ruleName", rule.getName());
        row.put("method", rule.getMethod());
        row.put("path", rule.getPath());
        row.put("statusCode", rule.getStatusCode());
        row.put("enabled", rule.isEnabled());
        row.put("specMethod", operation.method());
        row.put("specPath", operation.path());
        row.put("operationName", operation.name());
        row.put("operation", operation.key());
        row.put("issueCount", 0);
        row.put("issues", List.of());
        return row;
    }

    private Map<String, Object> skipped(Map<String, Object> row, String reason) {
        row.put("status", "skipped");
        row.put("message", reason);
        return row;
    }

    private Map<String, Object> issueRow(HttpMockRule rule, SpecOperation operation,
                                         int statusCode, String field, String keyword,
                                         String message) {
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("ruleId", rule.getId());
        issue.put("ruleName", rule.getName());
        issue.put("method", rule.getMethod());
        issue.put("path", rule.getPath());
        issue.put("statusCode", statusCode);
        issue.put("operation", operation.key());
        issue.put("operationName", operation.name());
        issue.put("field", field);
        issue.put("keyword", keyword);
        issue.put("message", message);
        return issue;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rowIssues(Map<String, Object> row) {
        Object value = row.get("issues");
        return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    private boolean methodMatches(HttpMockRule rule, String method) {
        return rule.getMethod() == null || "ANY".equalsIgnoreCase(rule.getMethod())
                || rule.getMethod().equalsIgnoreCase(method);
    }

    private int specificity(String path) {
        int score = 0;
        for (String segment : path.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if ("**".equals(segment)) {
                score -= 2;
            } else if ("*".equals(segment) || (segment.startsWith("{") && segment.endsWith("}"))) {
                score += 1;
            } else {
                score += 10;
            }
        }
        return score;
    }

    private JsonNode deref(JsonNode root, JsonNode node, Collection<String> notes) {
        if (node == null) {
            return null;
        }
        return OpenApiSchemaValidator.resolveRef(root, node, new ArrayList<>(notes));
    }

    private static String joinPath(String basePath, String pathTemplate) {
        String base = basePath == null ? "" : basePath.trim();
        String path = pathTemplate == null ? "" : pathTemplate.trim();
        String joined;
        if (base.isEmpty()) {
            joined = path.startsWith("/") ? path : "/" + path;
        } else if (path.isEmpty()) {
            joined = base;
        } else {
            joined = (base.endsWith("/") ? base.substring(0, base.length() - 1) : base)
                    + (path.startsWith("/") ? path : "/" + path);
        }
        joined = joined.replaceAll("/{2,}", "/");
        if (!joined.startsWith("/")) {
            joined = "/" + joined;
        }
        if (joined.length() > 1 && joined.endsWith("/")) {
            joined = joined.substring(0, joined.length() - 1);
        }
        return joined.isEmpty() ? "/" : joined;
    }

    private static boolean isJsonMedia(String mediaType) {
        if (mediaType == null || mediaType.isBlank()) {
            return true;
        }
        String normalized = normalizeMedia(mediaType);
        return "application/json".equals(normalized) || normalized.endsWith("+json")
                || normalized.endsWith("/json");
    }

    private static String normalizeMedia(String mediaType) {
        if (mediaType == null) {
            return "";
        }
        int semicolon = mediaType.indexOf(';');
        String value = semicolon >= 0 ? mediaType.substring(0, semicolon) : mediaType;
        return value.trim().toLowerCase(Locale.ROOT);
    }

    private boolean isBinarySchema(JsonNode root, JsonNode schema, Set<String> notes) {
        JsonNode resolved = deref(root, schema, notes);
        if (resolved == null) {
            return false;
        }
        JsonNode type = resolved.get("type");
        if (type != null && type.isTextual()) {
            String value = type.asText().toLowerCase(Locale.ROOT);
            if ("file".equals(value)) {
                return true;
            }
        }
        JsonNode format = resolved.get("format");
        return format != null && format.isTextual()
                && ("binary".equalsIgnoreCase(format.asText())
                || "byte".equalsIgnoreCase(format.asText()));
    }

    private static String rootMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "-" : value;
    }

    private record SpecOperation(String method, String path, String name, JsonNode operation) {
        String key() {
            return method + " " + path;
        }
    }

    private record Lookup(JsonNode schema, String media, String skip) {
        static Lookup skip(String reason) {
            return new Lookup(null, null, reason);
        }
    }
}
