package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Redacts credentials and bounds the size of everything that is written to invocation logs.
 * All methods are null/empty safe and never throw on malformed input.
 */
public final class LogSanitizer {

    /** Invocation log payloads are capped at 4KB (UTF-8) as required by the observability spec. */
    public static final int BODY_BYTE_LIMIT = 4096;
    public static final int HEADER_BYTE_LIMIT = 4096;

    private static final String MASK = "***";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern SENSITIVE_KEY = Pattern.compile(
            "(?i)(password|passwd|pwd|token|secret|authorization|cookie|api[-_]?key|access[-_]?token|refresh[-_]?token)");

    private static final Pattern TEXT_KEY_VALUE = Pattern.compile(
            "(?i)([\"']?(?:password|passwd|pwd|token|secret|authorization|cookie|api[-_]?key|access[-_]?token|refresh[-_]?token)[\"']?\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,&;}\\]]+)");

    private static final Pattern HEADER_LINE = Pattern.compile(
            "(?im)^((?:authorization|cookie|set-cookie|x-agent-token|x-mock-token)\\s*:\\s*).*$");

    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*\"?([A-Za-z0-9._-]+)");

    private static final List<String> BINARY_CONTENT_HINTS = List.of(
            "multipart/", "application/octet-stream", "application/pdf", "application/zip",
            "application/gzip", "application/x-protobuf", "image/", "audio/", "video/",
            "application/x-www-form-urlencoded;charset=binary");

    private static final List<String> TEXT_CONTENT_HINTS = List.of(
            "application/json", "text/", "application/xml", "application/x-www-form-urlencoded",
            "application/graphql", "application/javascript", "application/x-ndjson");

    private LogSanitizer() {
    }

    public static String headers(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Map<String, String> values = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : Collections.list(request.getHeaderNames())) {
            List<String> parts = Collections.list(request.getHeaders(name));
            String value = String.join(", ", parts);
            values.put(name, isSensitiveName(name) ? MASK : value);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(entry.getKey()).append(": ").append(singleLine(entry.getValue()));
        }
        return truncate(sb.toString(), HEADER_BYTE_LIMIT);
    }

    public static String body(String contentType, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (isBinary(contentType, bytes)) {
            return "[binary omitted: contentType=" + (contentType == null ? "unknown" : contentType)
                    + ", bytes=" + bytes.length + "]";
        }
        String text = new String(bytes, charsetOf(contentType));
        if (isJson(contentType, text)) {
            String sanitized = sanitizeJson(text);
            return truncate(sanitized != null ? sanitized : sanitizeText(text), BODY_BYTE_LIMIT);
        }
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("application/x-www-form-urlencoded")) {
            return truncate(sanitizeForm(text), BODY_BYTE_LIMIT);
        }
        return truncate(sanitizeText(text), BODY_BYTE_LIMIT);
    }

    /** Sanitizes free text such as agent method arguments or MQ message content. */
    public static String text(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        String trimmed = value.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            String sanitized = sanitizeJson(trimmed);
            if (sanitized != null) {
                return truncate(sanitized, BODY_BYTE_LIMIT);
            }
        }
        return truncate(sanitizeText(value), BODY_BYTE_LIMIT);
    }

    public static String truncate(String value, int byteLimit) {
        if (value == null) {
            return null;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= byteLimit) {
            return value;
        }
        int end = byteLimit;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8) + "...[truncated]";
    }

    public static boolean isSensitiveName(String name) {
        return name != null && SENSITIVE_KEY.matcher(name).find();
    }

    private static String sanitizeJson(String json) {
        try {
            JsonNode node = MAPPER.readTree(json);
            redactNode(node);
            return MAPPER.writeValueAsString(node);
        } catch (Exception e) {
            return null;
        }
    }

    private static void redactNode(JsonNode node) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> sensitiveFields = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (isSensitiveName(field.getKey())) {
                    sensitiveFields.add(field.getKey());
                } else {
                    redactNode(field.getValue());
                }
            }
            sensitiveFields.forEach(name -> object.put(name, MASK));
            return;
        }
        if (node.isArray()) {
            node.forEach(LogSanitizer::redactNode);
        }
    }

    private static String sanitizeForm(String text) {
        StringBuilder sb = new StringBuilder();
        for (String pair : text.split("&")) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                sb.append(pair);
                continue;
            }
            String key = pair.substring(0, eq);
            sb.append(key).append('=')
                    .append(isSensitiveName(key) ? MASK : pair.substring(eq + 1));
        }
        return sb.toString();
    }

    private static String sanitizeText(String text) {
        String result = text;
        Matcher headerMatcher = HEADER_LINE.matcher(result);
        result = headerMatcher.replaceAll("$1" + Matcher.quoteReplacement(MASK));
        Matcher keyMatcher = TEXT_KEY_VALUE.matcher(result);
        result = keyMatcher.replaceAll("$1" + Matcher.quoteReplacement(MASK));
        return result;
    }

    private static boolean isJson(String contentType, String text) {
        String lower = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (lower.contains("json")) {
            return true;
        }
        String trimmed = text.trim();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    private static boolean isBinary(String contentType, byte[] bytes) {
        String lower = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        for (String hint : BINARY_CONTENT_HINTS) {
            if (lower.contains(hint)) {
                return true;
            }
        }
        for (String hint : TEXT_CONTENT_HINTS) {
            if (lower.contains(hint)) {
                return false;
            }
        }
        // No useful content type: fall back to a conservative UTF-8 check for NUL bytes.
        int sample = Math.min(bytes.length, 512);
        for (int i = 0; i < sample; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static Charset charsetOf(String contentType) {
        if (contentType == null) {
            return StandardCharsets.UTF_8;
        }
        Matcher matcher = CHARSET.matcher(contentType);
        if (matcher.find()) {
            try {
                return Charset.forName(matcher.group(1));
            } catch (Exception ignored) {
                // fall through to UTF-8
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static String singleLine(String value) {
        if (value == null) {
            return "";
        }
        return value.replace('\r', ' ').replace('\n', ' ');
    }
}
