package com.example.mockagent.record;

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
 * Removes credentials before a recorded exchange leaves the business JVM.
 *
 * <p>The platform never wants Authorization/Cookie values, common token headers or password/token
 * fields in JSON and form bodies. The agent masks them here; the platform runs the same rules a
 * second time before persisting, so an older agent cannot store a raw secret either.</p>
 */
public final class Redactor {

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

    private static final Pattern SENSITIVE_FORM_FIELD = Pattern.compile(
            "(?i)(^|[&;])(password|passwd|pwd|secret|client_secret|access_token|refresh_token|"
                    + "id_token|auth_token|token|authorization|cookie|api[_-]?key)=([^&;]*)");

    private Redactor() {
    }

    public static Map<String, List<String>> headers(Map<String, List<String>> source) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        for (Map.Entry<String, List<String>> entry : source.entrySet()) {
            boolean sensitive = isSensitiveHeader(entry.getKey());
            List<String> values = new ArrayList<>();
            for (String value : entry.getValue()) {
                values.add(sensitive ? "***" : value);
            }
            result.put(entry.getKey(), values);
        }
        return result;
    }

    public static String query(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return rawQuery;
        }
        StringBuilder builder = new StringBuilder();
        for (String part : rawQuery.split("&", -1)) {
            if (builder.length() > 0) {
                builder.append('&');
            }
            int eq = part.indexOf('=');
            if (eq > 0 && isSensitiveField(part.substring(0, eq))) {
                builder.append(part, 0, eq + 1).append("***");
            } else {
                builder.append(part);
            }
        }
        return builder.toString();
    }

    /**
     * Masks values inside JSON (all nesting levels) and form/query style text. Plain text passes
     * through unchanged because masking arbitrary prose creates false positives; headers are
     * already covered by {@link #headers(Map)}.
     */
    public static String body(String body, String contentType) {
        if (body == null || body.isEmpty()) {
            return body;
        }
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.contains("json")) {
            String masked = maskJson(body);
            if (masked != null) {
                return masked;
            }
        }
        if (type.contains("x-www-form-urlencoded") || type.contains("graphql")
                || (!type.contains("json") && body.matches("(?s).*[=&].*"))) {
            return SENSITIVE_FORM_FIELD.matcher(body).replaceAll("$1$2=***");
        }
        return body;
    }

    private static String maskJson(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            maskNode(root);
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            // Malformed JSON: keep the raw text (headers/query are still masked) rather than
            // dropping a body that may be useful for reproducing the call.
            return null;
        }
    }

    private static void maskNode(JsonNode node) {
        if (node instanceof ObjectNode object) {
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                if (isSensitiveField(name)) {
                    object.set(name, TextNode.valueOf("***"));
                } else {
                    maskNode(object.get(name));
                }
            }
        } else if (node instanceof ArrayNode array) {
            array.forEach(Redactor::maskNode);
        }
    }

    private static boolean isSensitiveHeader(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        if (SENSITIVE_HEADERS.contains(normalized)) {
            return true;
        }
        return normalized.contains("token") || normalized.contains("apikey");
    }

    public static boolean isSensitiveField(String name) {
        if (name == null) {
            return false;
        }
        String normalized = normalize(name);
        if (SENSITIVE_FIELDS.contains(normalized)) {
            return true;
        }
        return normalized.endsWith("password") || normalized.endsWith("secret")
                || normalized.endsWith("token") || normalized.endsWith("apikey");
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    }
}
