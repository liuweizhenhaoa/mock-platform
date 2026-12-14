package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates a JSON sample against the common subset of OpenAPI schemas used by mock rules.
 *
 * <p>This is intentionally not a JSON Schema 2020-12 implementation. It resolves local
 * {@code $ref}s and checks the keywords that make a mock response visibly wrong to a caller:
 * {@code type}, {@code required}, {@code enum}, {@code nullable}/{@code x-nullable}, array
 * {@code items}, nested objects/properties and the {@code date}, {@code date-time} and
 * {@code uuid} string formats. Anything outside that subset is skipped rather than guessed.</p>
 */
final class OpenApiSchemaValidator {

    private static final int MAX_DEPTH = 32;
    private static final int MAX_ISSUES = 100;
    private static final Pattern UUID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    record Issue(String field, String keyword, String message) {
    }

    record Result(List<Issue> issues, List<String> notes) {
    }

    private final JsonNode root;
    private final List<Issue> issues = new ArrayList<>();
    private final Set<String> notes = new LinkedHashSet<>();

    private OpenApiSchemaValidator(JsonNode root) {
        this.root = root;
    }

    static Result validate(JsonNode root, JsonNode schema, JsonNode value) {
        OpenApiSchemaValidator validator = new OpenApiSchemaValidator(root);
        validator.walk(schema, value, "$", Set.of(), 0);
        return new Result(List.copyOf(validator.issues), List.copyOf(validator.notes));
    }

    /** Resolves a local JSON pointer reference; returns null for external or broken refs. */
    static JsonNode resolveRef(JsonNode root, JsonNode node, List<String> notes) {
        JsonNode current = node;
        int hops = 0;
        while (current != null && current.isObject() && current.has("$ref")) {
            JsonNode refNode = current.get("$ref");
            if (!refNode.isTextual()) {
                break;
            }
            String ref = refNode.asText();
            if (!ref.startsWith("#/")) {
                if (notes != null) {
                    notes.add("跳过外部引用 " + ref);
                }
                return null;
            }
            if (++hops > MAX_DEPTH) {
                if (notes != null) {
                    notes.add("引用层级超过 " + MAX_DEPTH + "，跳过 " + ref);
                }
                return null;
            }
            current = pointer(root, ref.substring(2));
            if (current == null) {
                if (notes != null) {
                    notes.add("无法解析引用 " + ref);
                }
                return null;
            }
        }
        return current;
    }

    private void walk(JsonNode schema, JsonNode value, String path, Set<String> refs, int depth) {
        if (schema == null || schema.isNull() || !schema.isObject()) {
            return;
        }
        if (depth > MAX_DEPTH || issues.size() >= MAX_ISSUES) {
            if (issues.size() >= MAX_ISSUES) {
                notes.add("问题数量超过 " + MAX_ISSUES + " 个，后续问题已截断");
            }
            return;
        }

        JsonNode resolved = schema;
        Set<String> nextRefs = refs;
        if (schema.has("$ref") && schema.get("$ref").isTextual()) {
            String ref = schema.get("$ref").asText();
            if (refs.contains(ref)) {
                notes.add("检测到循环引用 " + ref + "，跳过");
                return;
            }
            nextRefs = new LinkedHashSet<>(refs);
            nextRefs.add(ref);
            resolved = resolveRef(root, schema, new ArrayList<>(notes));
            if (resolved == null) {
                return;
            }
        }

        JsonNode allOf = resolved.get("allOf");
        if (allOf != null && allOf.isArray()) {
            for (JsonNode part : allOf) {
                walk(part, value, path, nextRefs, depth + 1);
            }
        }

        boolean nullable = resolved.path("nullable").asBoolean(false)
                || resolved.path("x-nullable").asBoolean(false)
                || hasNullType(resolved.get("type"));
        if (value == null || value.isNull()) {
            if (!nullable) {
                add(path, "nullable", "不允许为 null");
            }
            return;
        }

        JsonNode typeNode = resolved.get("type");
        if (typeNode != null && !typeMatches(typeNode, value)) {
            add(path, "type", "类型应为 " + typeLabel(typeNode) + "，实际为 " + actualType(value));
            return;
        }

        JsonNode enumNode = resolved.get("enum");
        if (enumNode != null && enumNode.isArray() && !inEnum(enumNode, value)) {
            add(path, "enum", "值 " + abbreviate(value.toString()) + " 不在枚举 "
                    + abbreviate(enumNode.toString()) + " 中");
        }

        if (value.isObject()) {
            walkObject(resolved, value, path, nextRefs, depth);
        } else if (value.isArray()) {
            JsonNode items = resolved.get("items");
            if (items != null && items.isObject()) {
                for (int i = 0; i < value.size(); i++) {
                    walk(items, value.get(i), path + "[" + i + "]", nextRefs, depth + 1);
                }
            }
        } else if (value.isTextual()) {
            checkFormat(resolved.get("format"), value.asText(), path);
        }
    }

    private void walkObject(JsonNode schema, JsonNode value, String path, Set<String> refs,
                            int depth) {
        JsonNode required = schema.get("required");
        if (required != null && required.isArray()) {
            for (JsonNode name : required) {
                if (!name.isTextual() || value.has(name.asText())) {
                    continue;
                }
                add(path + "." + name.asText(), "required",
                        "缺少必填字段 " + name.asText() + "（schema required）");
            }
        }
        JsonNode properties = schema.get("properties");
        if (properties == null || !properties.isObject()) {
            return;
        }
        var fields = properties.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (value.has(entry.getKey())) {
                walk(entry.getValue(), value.get(entry.getKey()),
                        path + "." + entry.getKey(), refs, depth + 1);
            }
        }
    }

    private void checkFormat(JsonNode formatNode, String text, String path) {
        if (formatNode == null || !formatNode.isTextual()) {
            return;
        }
        String format = formatNode.asText().toLowerCase(Locale.ROOT);
        switch (format) {
            case "date" -> {
                try {
                    if (text.length() != 10) {
                        throw new DateTimeParseException("date length", text, 0);
                    }
                    LocalDate.parse(text);
                } catch (RuntimeException e) {
                    add(path, "format", "不是合法的 date（应为 YYYY-MM-DD）");
                }
            }
            case "date-time" -> {
                if (!isDateTime(text)) {
                    add(path, "format", "不是合法的 date-time（应带时区，如 2024-01-01T00:00:00Z）");
                }
            }
            case "uuid" -> {
                if (!UUID.matcher(text).matches()) {
                    add(path, "format", "不是合法的 uuid");
                }
            }
            default -> {
                // Other formats (email, uri, password, ...) are outside the supported subset.
            }
        }
    }

    private boolean isDateTime(String text) {
        try {
            OffsetDateTime.parse(text);
            return true;
        } catch (RuntimeException ignored) {
            // Fall through to Instant for values such as 2024-01-01T00:00:00Z.
        }
        try {
            Instant.parse(text);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private boolean typeMatches(JsonNode typeNode, JsonNode value) {
        if (typeNode.isTextual()) {
            return matchesOne(typeNode.asText(), value);
        }
        if (typeNode.isArray()) {
            for (JsonNode type : typeNode) {
                if (type.isTextual() && matchesOne(type.asText(), value)) {
                    return true;
                }
            }
        }
        return true;
    }

    private boolean matchesOne(String type, JsonNode value) {
        return switch (type.toLowerCase(Locale.ROOT)) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            // OpenAPI "file" and vendor-specific types cannot be checked against JSON bodies.
            default -> true;
        };
    }

    private boolean hasNullType(JsonNode typeNode) {
        if (typeNode == null) {
            return false;
        }
        if (typeNode.isTextual()) {
            return "null".equalsIgnoreCase(typeNode.asText());
        }
        if (typeNode.isArray()) {
            for (JsonNode type : typeNode) {
                if (type.isTextual() && "null".equalsIgnoreCase(type.asText())) {
                    return true;
                }
            }
        }
        return false;
    }

    private String typeLabel(JsonNode typeNode) {
        if (typeNode.isTextual()) {
            return typeNode.asText();
        }
        List<String> labels = new ArrayList<>();
        for (JsonNode type : typeNode) {
            labels.add(type.asText());
        }
        return String.join("/", labels);
    }

    private String actualType(JsonNode value) {
        if (value.isObject()) {
            return "object";
        }
        if (value.isArray()) {
            return "array";
        }
        if (value.isTextual()) {
            return "string";
        }
        if (value.isIntegralNumber()) {
            return "integer";
        }
        if (value.isNumber()) {
            return "number";
        }
        if (value.isBoolean()) {
            return "boolean";
        }
        return value.getNodeType().name().toLowerCase(Locale.ROOT);
    }

    private boolean inEnum(JsonNode enumNode, JsonNode value) {
        for (JsonNode candidate : enumNode) {
            if (candidate.equals(value)) {
                return true;
            }
            if (candidate.isNumber() && value.isNumber()
                    && candidate.decimalValue().compareTo(value.decimalValue()) == 0) {
                return true;
            }
        }
        return false;
    }

    private void add(String field, String keyword, String message) {
        if (issues.size() < MAX_ISSUES) {
            issues.add(new Issue(field, keyword, message));
        }
    }

    private static String abbreviate(String text) {
        return text.length() <= 160 ? text : text.substring(0, 157) + "...";
    }

    private static JsonNode pointer(JsonNode root, String pointer) {
        if (root == null || pointer == null) {
            return null;
        }
        JsonNode current = root;
        for (String raw : pointer.split("/", -1)) {
            String token = raw.replace("~1", "/").replace("~0", "~");
            if (current == null) {
                return null;
            }
            if (current.isArray()) {
                try {
                    current = current.get(Integer.parseInt(token));
                } catch (NumberFormatException e) {
                    return null;
                }
            } else {
                current = current.get(token);
            }
        }
        return current;
    }
}
