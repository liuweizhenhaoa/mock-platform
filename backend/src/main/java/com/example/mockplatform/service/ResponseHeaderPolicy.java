package com.example.mockplatform.service;

import org.springframework.http.HttpHeaders;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates user-configured response headers and applies them to a mock response.
 *
 * <p>Hop-by-hop and framing headers are rejected at save time and filtered again at
 * response time. Platform-owned headers (X-Mock-*) and Content-Type are ignored, except the
 * SSE stream config pair X-Mock-Sse-Count / X-Mock-Sse-Interval which the platform reads and
 * echoes back. The platform sets X-Mock-Rule-Id / X-Mock-Delay-Ms itself, and content type always
 * comes from the rule's dedicated contentType field.</p>
 */
public final class ResponseHeaderPolicy {

    static final int MAX_NAME_LENGTH = 128;
    static final int MAX_VALUE_LENGTH = 4096;
    static final int MAX_DISTINCT_NAMES = 50;
    static final int MAX_VALUES_PER_NAME = 20;
    static final int MAX_TOTAL_VALUES = 200;

    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");

    private static final Set<String> FORBIDDEN = Set.of(
            "content-length", "transfer-encoding", "connection", "keep-alive",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "upgrade"
    );

    private ResponseHeaderPolicy() {
    }

    public static Map<String, List<String>> validateAndSanitize(Map<String, List<String>> input) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (input == null || input.isEmpty()) {
            return result;
        }
        if (input.size() > MAX_DISTINCT_NAMES) {
            throw new IllegalArgumentException(
                    "responseHeaders must contain at most " + MAX_DISTINCT_NAMES + " distinct header names");
        }
        int totalValues = 0;
        for (Map.Entry<String, List<String>> entry : input.entrySet()) {
            String name = entry.getKey() == null ? "" : entry.getKey().trim();
            if (name.isEmpty()) {
                throw new IllegalArgumentException("responseHeaders contains an empty header name");
            }
            if (name.length() > MAX_NAME_LENGTH) {
                throw new IllegalArgumentException(
                        "responseHeaders header name is longer than " + MAX_NAME_LENGTH + " characters: " + name);
            }
            if (!HEADER_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("responseHeaders has an invalid header name: " + name);
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (FORBIDDEN.contains(lower)) {
                throw new IllegalArgumentException(
                        "responseHeaders must not contain a hop-by-hop or framing header: " + name);
            }
            if (isPlatformOwned(lower)) {
                // Ignored rather than rejected: documenting an override is harmless, but it never takes effect.
                continue;
            }
            List<String> values = entry.getValue();
            if (values == null || values.isEmpty()) {
                throw new IllegalArgumentException("responseHeaders." + name + " must contain at least one value");
            }
            if (values.size() > MAX_VALUES_PER_NAME) {
                throw new IllegalArgumentException(
                        "responseHeaders." + name + " may contain at most " + MAX_VALUES_PER_NAME + " values");
            }
            for (String rawValue : values) {
                String value = rawValue == null ? "" : rawValue;
                if (value.length() > MAX_VALUE_LENGTH) {
                    throw new IllegalArgumentException(
                            "responseHeaders." + name + " value is longer than " + MAX_VALUE_LENGTH + " characters");
                }
                if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                    throw new IllegalArgumentException("responseHeaders." + name + " must not contain CR or LF");
                }
                totalValues++;
            }
            result.computeIfAbsent(name, key -> new java.util.ArrayList<>()).addAll(values);
        }
        if (totalValues > MAX_TOTAL_VALUES) {
            throw new IllegalArgumentException(
                    "responseHeaders may contain at most " + MAX_TOTAL_VALUES + " header values");
        }
        return result;
    }

    public static void apply(HttpHeaders target, Map<String, List<String>> configured) {
        if (configured == null || configured.isEmpty()) {
            return;
        }
        for (Map.Entry<String, List<String>> entry : configured.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.isBlank()) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (FORBIDDEN.contains(lower) || isPlatformOwned(lower)) {
                continue;
            }
            for (String value : entry.getValue()) {
                target.add(name, value == null ? "" : value);
            }
        }
    }

    /**
     * SSE 流式配置头（R42）显式放行：它们是平台读取的规则配置（事件数 / 事件间隔），
     * 同时作为证据头回显给调用方；其余 X-Mock-* 仍归平台独占。
     */
    private static final Set<String> SSE_CONFIG_HEADERS = Set.of(
            "x-mock-sse-count", "x-mock-sse-interval");

    private static boolean isPlatformOwned(String lowerName) {
        return (lowerName.startsWith("x-mock-") && !SSE_CONFIG_HEADERS.contains(lowerName))
                || "content-type".equals(lowerName);
    }
}
