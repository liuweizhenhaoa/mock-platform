package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Second line of defence for recorded traffic. The agent masks secrets before upload; the
 * platform repeats the check so a stale or third-party agent cannot persist credentials.
 */
final class RecordingSanitizer {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxyauthorization", "cookie", "setcookie",
            "xapikey", "apikey", "xauthtoken", "xaccesstoken",
            "xcsrftoken", "xxsrftoken", "xamzsecuritytoken");

    private static final Set<String> SENSITIVE_FIELDS = Set.of(
            "password", "passwd", "pwd", "secret", "clientsecret", "token",
            "accesstoken", "refreshtoken", "idtoken", "authtoken", "securitytoken",
            "authorization", "cookie", "setcookie", "apikey", "xapikey", "credential",
            "credentials", "privatekey");

    private static final Pattern FORM_FIELD = Pattern.compile(
            "(?i)(^|[&;])(password|passwd|pwd|secret|client_secret|access_token|refresh_token|"
                    + "id_token|auth_token|token|authorization|cookie|api[_-]?key)=([^&;]*)");

    private RecordingSanitizer() {
    }

    static Map<String, List<String>> headers(Map<String, List<String>> source) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        source.forEach((name, values) -> {
            boolean sensitive = sensitiveHeader(name);
            List<String> safe = new ArrayList<>();
            if (values != null) {
                for (String value : values) {
                    safe.add(sensitive ? "***" : value);
                }
            }
            result.put(name, safe);
        });
        return result;
    }

    static String query(String raw) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        StringBuilder builder = new StringBuilder();
        for (String part : raw.split("&", -1)) {
            if (builder.length() > 0) {
                builder.append('&');
            }
            int eq = part.indexOf('=');
            if (eq > 0 && sensitiveField(part.substring(0, eq))) {
                builder.append(part, 0, eq + 1).append("***");
            } else {
                builder.append(part);
            }
        }
        return builder.toString();
    }

    static String body(String body, String contentType) {
        if (body == null || body.isEmpty()) {
            return body;
        }
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.contains("json")) {
            try {
                JsonNode root = MAPPER.readTree(body);
                mask(root);
                return MAPPER.writeValueAsString(root);
            } catch (Exception ignored) {
                // Malformed JSON: fall through to form masking; headers are already masked.
            }
        }
        if (type.contains("x-www-form-urlencoded") || body.matches("(?s).*[=&].*")) {
            return FORM_FIELD.matcher(body).replaceAll("$1$2=***");
        }
        return body;
    }

    private static void mask(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (sensitiveField(name)) {
                    object.set(name, TextNode.valueOf("***"));
                } else {
                    mask(object.get(name));
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(RecordingSanitizer::mask);
        }
    }

    private static boolean sensitiveHeader(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        return SENSITIVE_HEADERS.contains(normalized)
                || normalized.contains("token") || normalized.contains("apikey");
    }

    private static boolean sensitiveField(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        return SENSITIVE_FIELDS.contains(normalized)
                || normalized.endsWith("password") || normalized.endsWith("secret")
                || normalized.endsWith("token") || normalized.endsWith("apikey");
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }
}
