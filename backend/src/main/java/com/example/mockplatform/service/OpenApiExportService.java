package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Exports the rules of one environment as an OpenAPI 3.0 document.
 *
 * <p>The export is intentionally lossy where OpenAPI cannot express a mock-platform concept:
 * wildcard segments become named path parameters, {@code ANY} rules live under the
 * {@code x-mock-any-method} path-item extension, and duplicate method+path rules are kept in
 * {@code x-mock-alternates}. Every such loss is reported in {@link Result#warnings()} so the
 * caller never has to guess why an imported document differs from the rules.</p>
 */
@Service
public class OpenApiExportService {

    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{([^{}]+)}");
    private static final Pattern UNSAFE_FILE_CHARS = Pattern.compile("[^A-Za-z0-9._-]");

    private final HttpRuleService ruleService;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final ObjectMapper objectMapper;

    public OpenApiExportService(HttpRuleService ruleService, ProjectService projectService,
                                JsonSupport jsonSupport, ObjectMapper objectMapper) {
        this.ruleService = ruleService;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.objectMapper = objectMapper;
    }

    public Result export(Long projectId, String environmentCode) {
        Project project = projectService.get(projectId);
        List<HttpMockRule> rules = ruleService.list(projectId, environmentCode);
        List<String> warnings = new ArrayList<>();
        Map<String, Map<String, Object>> pathItems = new LinkedHashMap<>();

        for (HttpMockRule rule : rules) {
            String openApiPath = toOpenApiPath(rule, warnings);
            Map<String, Object> pathItem = pathItems.computeIfAbsent(openApiPath,
                    key -> new LinkedHashMap<>());
            String operationKey = operationKey(rule.getMethod());
            Map<String, Object> operation = operation(rule, openApiPath, environmentCode, warnings);
            if (pathItem.containsKey(operationKey)) {
                duplicates(pathItem, operationKey).add(alternate(rule));
                warnings.add("规则 #" + rule.getId() + " 与同环境另一条规则重复（"
                        + rule.getMethod() + " " + rule.getPath() + "），已放入 x-mock-alternates");
            } else {
                pathItem.put(operationKey, operation);
            }
        }

        Map<String, Object> document = new LinkedHashMap<>();
        document.put("openapi", "3.0.3");
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("title", project.getName() + " Mock API");
        info.put("version", "1.0.0");
        info.put("description", "由 Mock Platform 从环境 " + environmentCode
                + " 的 " + rules.size() + " 条 HTTP 规则导出。");
        document.put("info", info);
        document.put("servers", List.of(Map.of(
                "url", "/mock/" + project.getCode(),
                "description", "Mock Platform 入口；请求需带 X-Mock-Env: " + environmentCode)));
        document.put("tags", List.of(Map.of(
                "name", "mock", "description", "Mock Platform HTTP rules")));
        document.put("paths", pathItems);

        try {
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(document);
            return new Result(fileName(project, environmentCode), content, warnings);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize OpenAPI document", e);
        }
    }

    private String toOpenApiPath(HttpMockRule rule, List<String> warnings) {
        String path = rule.getPath() == null || rule.getPath().isBlank() ? "/" : rule.getPath().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String[] segments = path.split("/", -1);
        int wildcard = 0;
        boolean changed = false;
        for (int i = 0; i < segments.length; i++) {
            if ("*".equals(segments[i]) || "**".equals(segments[i])) {
                wildcard++;
                segments[i] = "{wildcard" + wildcard + "}";
                changed = true;
            }
        }
        String converted = String.join("/", segments);
        if (changed) {
            warnings.add("规则 #" + rule.getId() + " 的通配路径 " + rule.getPath()
                    + " 已导出为 " + converted + "（OpenAPI 不支持通配段）");
        }
        return converted;
    }

    private Map<String, Object> operation(HttpMockRule rule, String openApiPath,
                                          String environmentCode, List<String> warnings) {
        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("summary", rule.getName());
        operation.put("operationId", "mock-" + rule.getId());
        operation.put("tags", List.of("mock"));
        operation.put("x-mock-rule-id", rule.getId());
        operation.put("x-mock-priority", rule.getPriority());
        operation.put("x-mock-enabled", rule.isEnabled());
        operation.put("x-mock-path", rule.getPath());
        operation.put("x-mock-environment", environmentCode);
        if (rule.getResponseSequence() != null && !rule.getResponseSequence().isEmpty()) {
            operation.put("x-mock-sequence", rule.getResponseSequence());
            warnings.add("规则 #" + rule.getId() + " 的有状态响应序列已写入 x-mock-sequence 扩展；"
                    + "第三方 OpenAPI 工具会忽略该扩展，重新导入本平台时可还原");
        }
        if (rule.getFaultInjection() != null) {
            operation.put("x-mock-fault", rule.getFaultInjection());
            warnings.add("规则 #" + rule.getId() + " 的故障注入（"
                    + FaultInjectionSupport.label(rule.getFaultInjection())
                    + "）已写入 x-mock-fault 扩展；第三方 OpenAPI 工具会忽略该扩展，重新导入本平台时可还原");
        }
        if (rule.getMethod() != null && "ANY".equalsIgnoreCase(rule.getMethod())) {
            operation.put("x-mock-any-method", true);
            warnings.add("规则 #" + rule.getId() + " 匹配任意方法，已导出到 x-mock-any-method 扩展");
        }
        if (rule.getTargetHost() != null && !rule.getTargetHost().isBlank()) {
            operation.put("x-mock-target-host", rule.getTargetHost());
        }
        if (rule.getSourceIps() != null && !rule.getSourceIps().isBlank()) {
            operation.put("x-mock-source-ips", rule.getSourceIps());
        }
        JsonNode matchConditions = jsonSupport.readTreeStrictOrNull(rule.getMatchConditions());
        if (matchConditions != null) {
            operation.put("x-mock-match-conditions", matchConditions);
            warnings.add("规则 #" + rule.getId() + " 的条件匹配已写入 x-mock-match-conditions 扩展；"
                    + "第三方 OpenAPI 工具会忽略该扩展，重新导入本平台时可还原");
        }
        if (rule.getExpiresAt() != null) {
            operation.put("x-mock-expires-at", rule.getExpiresAt().toString());
        }
        if (!rule.isEnabled()) {
            operation.put("x-mock-disabled", true);
        }

        List<Map<String, Object>> parameters = new ArrayList<>();
        pathParameters(openApiPath, parameters);
        queryParameters(rule, parameters, warnings);
        headerParameters(rule, parameters, warnings);
        parameters.add(headerParameter("X-Mock-Env", "目标环境编码", environmentCode));
        operation.put("parameters", parameters);

        requestBody(rule, operation, warnings);
        operation.put("responses", Map.of(String.valueOf(rule.getStatusCode()),
                response(rule, warnings)));
        return operation;
    }

    private void pathParameters(String openApiPath, List<Map<String, Object>> parameters) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = PATH_VARIABLE.matcher(openApiPath);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        for (String name : names) {
            Map<String, Object> parameter = new LinkedHashMap<>();
            parameter.put("name", name);
            parameter.put("in", "path");
            parameter.put("required", true);
            parameter.put("schema", Map.of("type", "string"));
            parameters.add(parameter);
        }
    }

    private void queryParameters(HttpMockRule rule, List<Map<String, Object>> parameters,
                                 List<String> warnings) {
        for (Map.Entry<String, String> entry : stringMap(rule.getMatchQuery(), "查询匹配", rule, warnings)
                .entrySet()) {
            Map<String, Object> parameter = new LinkedHashMap<>();
            parameter.put("name", entry.getKey());
            parameter.put("in", "query");
            parameter.put("required", false);
            parameter.put("schema", Map.of("type", "string"));
            parameter.put("example", entry.getValue());
            parameter.put("x-mock-match", "equals");
            parameters.add(parameter);
        }
    }

    private void headerParameters(HttpMockRule rule, List<Map<String, Object>> parameters,
                                  List<String> warnings) {
        for (Map.Entry<String, String> entry : stringMap(rule.getMatchHeaders(), "Header 匹配", rule, warnings)
                .entrySet()) {
            Map<String, Object> parameter = headerParameter(entry.getKey(), "规则匹配条件", entry.getValue());
            parameter.put("x-mock-match", "contains");
            parameters.add(parameter);
        }
    }

    private Map<String, Object> headerParameter(String name, String description, String example) {
        Map<String, Object> parameter = new LinkedHashMap<>();
        parameter.put("name", name);
        parameter.put("in", "header");
        parameter.put("required", false);
        parameter.put("description", description);
        parameter.put("schema", Map.of("type", "string"));
        if (example != null) {
            parameter.put("example", example);
        }
        return parameter;
    }

    private void requestBody(HttpMockRule rule, Map<String, Object> operation, List<String> warnings) {
        String matchType = rule.getBodyMatchType() == null ? "NONE" : rule.getBodyMatchType();
        if (!"NONE".equals(matchType)) {
            operation.put("x-mock-body-match-type", matchType);
            if (rule.getBodyMatchValue() != null && !rule.getBodyMatchValue().isBlank()) {
                operation.put("x-mock-body-match-value", rule.getBodyMatchValue());
            }
        }
        JsonNode conditions = jsonSupport.readTreeStrictOrNull(rule.getMatchBody());
        if (conditions != null) {
            operation.put("x-mock-match-body", conditions);
        }
        if ("NONE".equals(matchType) && conditions == null) {
            return;
        }
        Map<String, Object> media = new LinkedHashMap<>();
        media.put("schema", Map.of("type", "object"));
        if (rule.getBodyMatchValue() != null && !rule.getBodyMatchValue().isBlank()) {
            JsonNode example = jsonSupport.readTreeStrictOrNull(rule.getBodyMatchValue());
            if (example == null) {
                warnings.add("规则 #" + rule.getId() + " 的请求体匹配值不是合法 JSON，示例以字符串导出");
                media.put("example", rule.getBodyMatchValue());
            } else {
                media.put("example", example);
            }
        }
        operation.put("requestBody", Map.of(
                "required", false,
                "content", Map.of(contentType(rule), media)));
    }

    private Map<String, Object> response(HttpMockRule rule, List<String> warnings) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("description", "Mock 响应（规则 #" + rule.getId() + "）");
        Map<String, Object> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : rule.getResponseHeaders().entrySet()) {
            String example = entry.getValue() == null || entry.getValue().isEmpty()
                    ? null : entry.getValue().get(0);
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("schema", Map.of("type", "string"));
            if (example != null) {
                header.put("example", example);
            }
            headers.put(entry.getKey(), header);
        }
        if (!headers.isEmpty()) {
            response.put("headers", headers);
        }
        String body = rule.getResponseBody();
        if (body != null && !body.isBlank()) {
            Map<String, Object> media = new LinkedHashMap<>();
            media.put("schema", Map.of());
            JsonNode example = jsonSupport.readTreeStrictOrNull(body);
            if (example == null) {
                media.put("example", body);
                if (body.contains("{{")) {
                    media.put("x-mock-template", true);
                    warnings.add("规则 #" + rule.getId() + " 的响应体含动态占位，已原样作为字符串示例导出");
                }
            } else {
                media.put("example", example);
            }
            response.put("content", Map.of(contentType(rule), media));
        } else if (rule.getDelayMs() > 0) {
            response.put("x-mock-delay-ms", rule.getDelayMs());
        }
        return response;
    }

    private String contentType(HttpMockRule rule) {
        return rule.getContentType() == null || rule.getContentType().isBlank()
                ? "application/json" : rule.getContentType();
    }

    private Map<String, String> stringMap(String json, String label, HttpMockRule rule,
                                          List<String> warnings) {
        try {
            return jsonSupport.readStringMap(json);
        } catch (IllegalArgumentException e) {
            warnings.add("规则 #" + rule.getId() + " 的" + label + "无法解析，已跳过");
            return Map.of();
        }
    }

    private String operationKey(String method) {
        if (method == null || method.isBlank() || "ANY".equalsIgnoreCase(method)) {
            return "x-mock-any-method";
        }
        return method.toLowerCase(Locale.ROOT);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> duplicates(Map<String, Object> pathItem, String operationKey) {
        Map<String, Object> operation = (Map<String, Object>) pathItem.get(operationKey);
        return (List<Map<String, Object>>) operation.computeIfAbsent(
                "x-mock-alternates", key -> new ArrayList<>());
    }

    private Map<String, Object> alternate(HttpMockRule rule) {
        Map<String, Object> alternate = new LinkedHashMap<>();
        alternate.put("x-mock-rule-id", rule.getId());
        alternate.put("summary", rule.getName());
        alternate.put("priority", rule.getPriority());
        alternate.put("enabled", rule.isEnabled());
        alternate.put("statusCode", rule.getStatusCode());
        return alternate;
    }

    private String fileName(Project project, String environmentCode) {
        String base = project.getCode() + "-" + environmentCode + "-openapi";
        return UNSAFE_FILE_CHARS.matcher(base).replaceAll("-") + ".json";
    }

    public record Result(String fileName, byte[] content, List<String> warnings) {
    }
}
