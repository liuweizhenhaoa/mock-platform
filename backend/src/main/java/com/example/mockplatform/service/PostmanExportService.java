package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Exports one environment as a Postman Collection v2.1 file. The export mirrors the OpenAPI
 * export: request URL/headers/query come from the rule matchers, saved examples come from the
 * rule response, and lossy conversions are reported as warnings.
 */
@Service
public class PostmanExportService {

    private static final Pattern UNSAFE_FILE_CHARS = Pattern.compile("[^A-Za-z0-9._-]");

    private final HttpRuleService ruleService;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final ObjectMapper objectMapper;

    public PostmanExportService(HttpRuleService ruleService, ProjectService projectService,
                                JsonSupport jsonSupport, ObjectMapper objectMapper) {
        this.ruleService = ruleService;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.objectMapper = objectMapper;
    }

    public Result export(Long projectId, String environmentCode) {
        Project project = projectService.get(projectId);
        List<HttpMockRule> rules = ruleService.list(projectId, environmentCode);
        List<String> warnings = new java.util.ArrayList<>();

        ObjectNode root = objectMapper.createObjectNode();
        ObjectNode info = root.putObject("info");
        info.put("_postman_id", UUID.randomUUID().toString());
        info.put("name", project.getName() + " · " + environmentCode);
        info.put("description", "由 Mock Platform 从环境 " + environmentCode + " 的 "
                + rules.size() + " 条 HTTP 规则导出。请把集合变量 baseUrl 改成实际平台地址。");
        info.put("schema", "https://schema.getpostman.com/json/collection/v2.1.0/collection.json");
        ObjectNode variable = root.putArray("variable").addObject();
        variable.put("key", "baseUrl");
        variable.put("value", "http://localhost:8081/mock/" + project.getCode());
        root.putObject("auth").put("type", "noauth");

        ArrayNode items = root.putArray("item");
        Set<String> identities = new HashSet<>();
        for (HttpMockRule rule : rules) {
            String identity = (rule.getMethod() == null ? "" : rule.getMethod()) + " " + rule.getPath();
            if (!identities.add(identity)) {
                warnings.add("规则 #" + rule.getId() + " 与同环境另一条规则重复（" + identity
                        + "）；Postman 集合仍会保留，但再次导入时只能保留第一条");
            }
            items.add(item(rule, environmentCode, warnings));
        }
        try {
            byte[] content = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(root);
            return new Result(fileName(project, environmentCode), content, warnings);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize Postman collection", e);
        }
    }

    private ObjectNode item(HttpMockRule rule, String environmentCode, List<String> warnings) {
        ObjectNode item = objectMapper.createObjectNode();
        item.put("name", rule.getName());
        if (!rule.isEnabled()) {
            item.put("description", "规则已禁用");
        }
        if (rule.getResponseSequence() != null && !rule.getResponseSequence().isEmpty()) {
            warnings.add("规则 #" + rule.getId() + " 的有状态响应序列无法用 Postman 集合表达，已忽略；"
                    + "请改用 OpenAPI 导出（x-mock-sequence）");
        }
        ObjectNode request = item.putObject("request");
        request.put("method", rule.getMethod() == null ? "GET" : rule.getMethod().toUpperCase(Locale.ROOT));
        request.putObject("auth").put("type", "noauth");

        String postmanPath = toPostmanPath(rule, warnings);
        Map<String, String> query = stringMap(rule.getMatchQuery(), "查询匹配", rule, warnings);
        StringBuilder raw = new StringBuilder("{{baseUrl}}").append(postmanPath);
        if (!query.isEmpty()) {
            raw.append('?');
            boolean first = true;
            for (Map.Entry<String, String> entry : query.entrySet()) {
                if (!first) {
                    raw.append('&');
                }
                first = false;
                raw.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
            }
        }
        ObjectNode url = request.putObject("url");
        url.put("raw", raw.toString());
        ArrayNode pathSegments = url.putArray("path");
        for (String segment : postmanPath.split("/")) {
            if (!segment.isEmpty()) {
                pathSegments.add(segment);
            }
        }
        if (!query.isEmpty()) {
            ArrayNode queryArray = url.putArray("query");
            for (Map.Entry<String, String> entry : query.entrySet()) {
                ObjectNode queryItem = queryArray.addObject();
                queryItem.put("key", entry.getKey());
                queryItem.put("value", entry.getValue());
            }
        }

        ArrayNode headers = request.putArray("header");
        headers.addObject().put("key", "X-Mock-Env").put("value", environmentCode);
        for (Map.Entry<String, String> entry : stringMap(rule.getMatchHeaders(), "Header 匹配", rule, warnings)
                .entrySet()) {
            headers.addObject().put("key", entry.getKey()).put("value", entry.getValue());
        }
        requestBody(rule, request);

        ArrayNode responses = item.putArray("response");
        responses.add(response(rule, request));
        return item;
    }

    private void requestBody(HttpMockRule rule, ObjectNode request) {
        String type = rule.getBodyMatchType() == null ? "NONE" : rule.getBodyMatchType();
        String value = rule.getBodyMatchValue();
        if ("NONE".equals(type) || value == null || value.isBlank()) {
            return;
        }
        ObjectNode body = request.putObject("body");
        body.put("mode", "raw");
        body.put("raw", value);
        ObjectNode options = body.putObject("options").putObject("raw");
        options.put("language", "json");
    }

    private ObjectNode response(HttpMockRule rule, ObjectNode request) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("name", "Mock response");
        response.set("originalRequest", request.deepCopy());
        response.put("status", reason(rule.getStatusCode()));
        response.put("code", rule.getStatusCode());
        response.put("_postman_previewlanguage", previewLanguage(rule.getContentType()));
        ArrayNode headers = response.putArray("header");
        Set<String> seen = new HashSet<>();
        String contentType = rule.getContentType() == null || rule.getContentType().isBlank()
                ? "application/json" : rule.getContentType();
        headers.addObject().put("key", "Content-Type").put("value", contentType);
        seen.add("content-type");
        if (rule.getResponseHeaders() != null) {
            for (Map.Entry<String, List<String>> entry : rule.getResponseHeaders().entrySet()) {
                if (entry.getKey() == null || !seen.add(entry.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String value = entry.getValue() == null || entry.getValue().isEmpty()
                        ? "" : entry.getValue().get(0);
                headers.addObject().put("key", entry.getKey()).put("value", value);
            }
        }
        if (rule.getResponseBody() != null) {
            response.put("body", rule.getResponseBody());
        }
        return response;
    }

    private String toPostmanPath(HttpMockRule rule, List<String> warnings) {
        String path = rule.getPath() == null || rule.getPath().isBlank() ? "/" : rule.getPath().trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String[] segments = path.split("/", -1);
        int wildcard = 0;
        boolean changed = false;
        for (int i = 0; i < segments.length; i++) {
            String segment = segments[i];
            if (segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2) {
                segments[i] = ":" + segment.substring(1, segment.length() - 1);
                changed = true;
            } else if ("*".equals(segment) || "**".equals(segment)) {
                wildcard++;
                segments[i] = ":wildcard" + wildcard;
                changed = true;
            }
        }
        String converted = String.join("/", segments);
        if (changed) {
            warnings.add("规则 #" + rule.getId() + " 的路径 " + rule.getPath()
                    + " 已转换为 Postman 路径参数 " + converted);
        }
        return converted;
    }

    private Map<String, String> stringMap(String json, String label, HttpMockRule rule,
                                          List<String> warnings) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return new LinkedHashMap<>(jsonSupport.readStringMap(json));
        } catch (IllegalArgumentException e) {
            warnings.add("规则 #" + rule.getId() + " 的" + label + "无法解析，已跳过");
            return new LinkedHashMap<>();
        }
    }

    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private String previewLanguage(String contentType) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.contains("json")) {
            return "json";
        }
        if (type.contains("xml")) {
            return "xml";
        }
        if (type.contains("html")) {
            return "html";
        }
        return "text";
    }

    private String reason(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 409 -> "Conflict";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            default -> code >= 400 ? "Error" : "OK";
        };
    }

    private String fileName(Project project, String environmentCode) {
        String base = project.getCode() + "-" + environmentCode + "-postman";
        return UNSAFE_FILE_CHARS.matcher(base).replaceAll("-") + ".json";
    }

    public record Result(String fileName, byte[] content, List<String> warnings) {
    }
}
