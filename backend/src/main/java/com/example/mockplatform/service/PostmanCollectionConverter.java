package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.ImportError;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Converts a Postman Collection v2.x document into the OpenAPI 3 shape consumed by
 * {@link OpenApiSpecParser}. Converting instead of writing a second importer keeps preview,
 * conflict detection, specHash and execute semantics identical for both sources.
 *
 * <p>Only request metadata and saved example responses are used. Postman scripts, auth, cookies
 * and environment substitution are intentionally ignored; the platform mocks the platform, not
 * Postman's runtime.</p>
 */
public final class PostmanCollectionConverter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> SKIP_HEADERS = Set.of(
            "host", "content-length", "content-type", "connection", "accept-encoding",
            "user-agent", "postman-token", "cache-control", "x-mock-env");
    private static final int MAX_ITEMS = 2000;

    private PostmanCollectionConverter() {
    }

    public static boolean isPostmanCollection(JsonNode document) {
        if (document == null || !document.isObject() || !document.path("item").isArray()) {
            return false;
        }
        JsonNode info = document.path("info");
        if (!info.isObject()) {
            return false;
        }
        String schema = info.path("schema").asText("");
        return schema.toLowerCase(Locale.ROOT).contains("postman")
                || info.has("_postman_id");
    }

    public static JsonNode toOpenApi(JsonNode collection) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("openapi", "3.0.3");
        ObjectNode info = root.putObject("info");
        String collectionName = text(collection.path("info").path("name"));
        info.put("title", collectionName.isBlank() ? "Postman Collection" : collectionName);
        info.put("version", "1.0.0");
        String description = description(collection.path("info").path("description"));
        info.put("description", description.isBlank()
                ? "由 Postman Collection 转换后导入" : description);

        ObjectNode paths = root.putObject("paths");
        Counter counter = new Counter();
        walk(collection.path("item"), paths, counter);
        if (counter.count == 0) {
            throw ImportException.validation("Postman Collection 中没有可导入的请求",
                    List.of(new ImportError("item", null, "item",
                            "需要至少一个带 URL 的 request；文件夹本身不会生成规则")));
        }
        if (counter.count > MAX_ITEMS) {
            throw ImportException.validation("Postman Collection 请求过多",
                    List.of(new ImportError("item", null, "item",
                            "请求数 " + counter.count + " 超过上限 " + MAX_ITEMS)));
        }
        return root;
    }

    private static void walk(JsonNode items, ObjectNode paths, Counter counter) {
        if (items == null || !items.isArray()) {
            return;
        }
        for (JsonNode item : items) {
            if (item.has("item")) {
                walk(item.get("item"), paths, counter);
                continue;
            }
            if (item.has("request")) {
                counter.count++;
                addRequest(item, paths, counter);
            }
        }
    }

    private static void addRequest(JsonNode item, ObjectNode paths, Counter counter) {
        JsonNode request = item.path("request");
        String method = "GET";
        JsonNode url = null;
        String requestDescription = "";
        JsonNode headers = null;
        JsonNode body = null;
        if (request.isTextual()) {
            url = request;
        } else {
            method = text(request.path("method"));
            if (method.isBlank()) {
                method = "GET";
            }
            url = request.path("url");
            requestDescription = description(request.path("description"));
            headers = request.path("header");
            body = request.path("body");
        }
        String path = openApiPath(url);
        if (path == null) {
            return;
        }
        String operationKey = method.toLowerCase(Locale.ROOT);
        ObjectNode pathItem = paths.has(path) && paths.get(path).isObject()
                ? (ObjectNode) paths.get(path) : paths.putObject(path);
        if (pathItem.has(operationKey)) {
            // OpenAPI cannot hold two operations with the same method+path. Keep the first one;
            // the collection order in Postman has no stable priority that we could map.
            return;
        }
        ObjectNode operation = pathItem.putObject(operationKey);
        String name = text(item.path("name"));
        operation.put("summary", name.isBlank() ? method + " " + path : name);
        operation.put("operationId", "postman-" + counter.sequence++);
        if (!requestDescription.isBlank()) {
            operation.put("description", requestDescription);
        }

        ArrayNode parameters = operation.putArray("parameters");
        addPathParameters(path, parameters);
        addQueryParameters(url, parameters);
        addHeaderParameters(headers, parameters);
        addRequestBody(body, operation, headers);
        addResponse(item.path("response"), operation, headers);
    }

    private static String openApiPath(JsonNode url) {
        String raw = "";
        JsonNode pathArray = null;
        if (url == null || url.isNull()) {
            return null;
        }
        if (url.isTextual()) {
            raw = url.asText();
        } else {
            raw = text(url.path("raw"));
            JsonNode candidate = url.path("path");
            if (candidate.isArray()) {
                pathArray = candidate;
            }
        }
        String path = extractPath(raw);
        if ((path == null || path.isBlank()) && pathArray != null) {
            StringBuilder builder = new StringBuilder();
            for (JsonNode segment : pathArray) {
                String value = text(segment);
                if (value.isBlank() && segment.isObject()) {
                    value = ":" + text(segment.path("value"));
                }
                if (!value.isBlank()) {
                    builder.append('/').append(value);
                }
            }
            path = builder.toString();
        }
        if (path == null || path.isBlank()) {
            return null;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        path = path.replaceAll("/{2,}", "/");
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return convertSegments(path);
    }

    private static String extractPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String value = raw.trim();
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        if (value.startsWith("http://") || value.startsWith("https://")) {
            try {
                String path = java.net.URI.create(value).getPath();
                return path == null ? "/" : path;
            } catch (IllegalArgumentException e) {
                int slash = value.indexOf('/', value.indexOf("//") + 2);
                return slash < 0 ? "/" : value.substring(slash);
            }
        }
        int slash = value.indexOf('/');
        return slash < 0 ? "/" : value.substring(slash);
    }

    private static String convertSegments(String path) {
        StringBuilder builder = new StringBuilder();
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty()) {
                continue;
            }
            String converted = segment;
            if (segment.startsWith(":") && segment.length() > 1) {
                converted = "{" + safeName(segment.substring(1)) + "}";
            } else if (segment.startsWith("{{") && segment.endsWith("}}") && segment.length() > 4) {
                converted = "{" + safeName(segment.substring(2, segment.length() - 2)) + "}";
            }
            builder.append('/').append(converted);
        }
        return builder.length() == 0 ? "/" : builder.toString();
    }

    private static String safeName(String value) {
        String name = value == null ? "" : value.replaceAll("[^A-Za-z0-9_.-]", "_");
        return name.isBlank() ? "id" : name;
    }

    private static void addPathParameters(String path, ArrayNode parameters) {
        for (String segment : path.split("/")) {
            if (segment.startsWith("{") && segment.endsWith("}") && segment.length() > 2) {
                ObjectNode parameter = parameters.addObject();
                parameter.put("name", segment.substring(1, segment.length() - 1));
                parameter.put("in", "path");
                parameter.put("required", true);
                parameter.putObject("schema").put("type", "string");
            }
        }
    }

    private static void addQueryParameters(JsonNode url, ArrayNode parameters) {
        JsonNode query = url != null && url.isObject() ? url.path("query") : null;
        if (query == null || !query.isArray()) {
            return;
        }
        for (JsonNode item : query) {
            if (item.path("disabled").asBoolean(false)) {
                continue;
            }
            String key = text(item.path("key"));
            if (key.isBlank()) {
                continue;
            }
            ObjectNode parameter = parameters.addObject();
            parameter.put("name", key);
            parameter.put("in", "query");
            parameter.put("required", false);
            parameter.putObject("schema").put("type", "string");
            parameter.put("example", text(item.path("value")));
            parameter.put("x-mock-match", "equals");
        }
    }

    private static void addHeaderParameters(JsonNode headers, ArrayNode parameters) {
        if (headers == null || !headers.isArray()) {
            return;
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode item : headers) {
            if (item.path("disabled").asBoolean(false)) {
                continue;
            }
            String key = text(item.path("key"));
            if (key.isBlank() || !seen.add(key.toLowerCase(Locale.ROOT))
                    || SKIP_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                continue;
            }
            ObjectNode parameter = parameters.addObject();
            parameter.put("name", key);
            parameter.put("in", "header");
            parameter.put("required", false);
            parameter.putObject("schema").put("type", "string");
            parameter.put("example", text(item.path("value")));
            parameter.put("x-mock-match", "contains");
        }
    }

    private static void addRequestBody(JsonNode body, ObjectNode operation, JsonNode headers) {
        if (body == null || !body.isObject()) {
            return;
        }
        String mode = text(body.path("mode"));
        String raw = "";
        if ("raw".equals(mode)) {
            raw = text(body.path("raw"));
        }
        if (raw.isBlank()) {
            return;
        }
        String mediaType = requestContentType(headers);
        ObjectNode content = operation.putObject("requestBody")
                .put("required", false)
                .putObject("content");
        ObjectNode media = content.putObject(mediaType);
        media.putObject("schema").put("type", "object");
        JsonNode parsed = parseJson(raw);
        media.set("example", parsed == null ? MAPPER.getNodeFactory().textNode(raw) : parsed);
    }

    private static void addResponse(JsonNode responses, ObjectNode operation, JsonNode requestHeaders) {
        JsonNode chosen = null;
        if (responses != null && responses.isArray()) {
            for (JsonNode candidate : responses) {
                int code = candidate.path("code").asInt(0);
                if (code >= 200 && code < 300) {
                    chosen = candidate;
                    break;
                }
            }
            if (chosen == null && !responses.isEmpty()) {
                chosen = responses.get(0);
            }
        }
        int code = chosen == null ? 200 : chosen.path("code").asInt(200);
        if (code < 100 || code > 599) {
            code = 200;
        }
        ObjectNode response = operation.putObject("responses").putObject(String.valueOf(code));
        String status = chosen == null ? "OK" : text(chosen.path("status"));
        response.put("description", status.isBlank() ? "Postman example response" : status);

        String mediaType = responseContentType(chosen, requestHeaders);
        JsonNode headers = chosen == null ? null : chosen.path("header");
        Set<String> seen = new HashSet<>();
        if (headers != null && headers.isArray()) {
            ObjectNode responseHeaders = response.putObject("headers");
            for (JsonNode item : headers) {
                String key = text(item.path("key"));
                if (key.isBlank() || !seen.add(key.toLowerCase(Locale.ROOT))
                        || SKIP_HEADERS.contains(key.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                ObjectNode header = responseHeaders.putObject(key);
                header.putObject("schema").put("type", "string");
                header.put("example", text(item.path("value")));
            }
        }
        String body = chosen == null ? "" : text(chosen.path("body"));
        if (!body.isBlank()) {
            ObjectNode media = response.putObject("content").putObject(mediaType);
            media.putObject("schema");
            JsonNode parsed = parseJson(body);
            media.set("example", parsed == null ? MAPPER.getNodeFactory().textNode(body) : parsed);
        }
    }

    private static String requestContentType(JsonNode headers) {
        return headerValue(headers, "content-type", "application/json");
    }

    private static String responseContentType(JsonNode response, JsonNode requestHeaders) {
        String media = headerValue(response == null ? null : response.path("header"),
                "content-type", "");
        if (!media.isBlank()) {
            return media;
        }
        String language = response == null ? "" : text(response.path("_postman_previewlanguage"));
        if ("json".equalsIgnoreCase(language)) {
            return "application/json";
        }
        return requestContentType(requestHeaders);
    }

    private static String headerValue(JsonNode headers, String name, String fallback) {
        if (headers != null && headers.isArray()) {
            for (JsonNode item : headers) {
                if (!item.path("disabled").asBoolean(false)
                        && name.equalsIgnoreCase(text(item.path("key")))) {
                    return text(item.path("value"));
                }
            }
        }
        return fallback;
    }

    private static JsonNode parseJson(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) {
            return null;
        }
        try {
            return MAPPER.readTree(trimmed);
        } catch (Exception e) {
            return null;
        }
    }

    private static String description(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        return text(node.path("content"));
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? "" : node.asText("");
    }

    private static final class Counter {
        private int count;
        private int sequence;
    }
}
