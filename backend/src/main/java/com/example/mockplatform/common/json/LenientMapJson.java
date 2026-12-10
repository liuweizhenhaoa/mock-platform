package com.example.mockplatform.common.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Shared parsing for request fields that accept both a real JSON object and a string containing
 * a JSON object. The read API serialises stored maps as strings, so a client that GETs a rule and
 * PUTs it back verbatim naturally sends the string form; rejecting it forced an opaque 500.
 */
final class LenientMapJson {

    private static final ObjectMapper PARSER = new ObjectMapper();

    private LenientMapJson() {
    }

    /**
     * Parses a string token as a JSON object. A blank string is treated as "no entries" so an
     * empty form field behaves like an empty map instead of a null one.
     */
    static JsonNode asObject(String raw, DeserializationContext ctxt, Class<?> target) throws JsonMappingException {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = PARSER.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(raw);
        } catch (JsonProcessingException e) {
            throw ctxt.weirdStringException(raw, target,
                    "不是合法的 JSON 对象：" + e.getOriginalMessage());
        }
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            throw ctxt.weirdStringException(raw, target,
                    "必须是 JSON 对象，例如 {\"X-Mock-Scenario\":\"pay-timeout\"}");
        }
        return node;
    }

    static String scalarText(JsonNode value, DeserializationContext ctxt, String field) throws JsonMappingException {
        if (value == null || value.isNull()) {
            return "";
        }
        if (value.isValueNode()) {
            return value.asText();
        }
        throw (JsonMappingException) ctxt.reportInputMismatch(Object.class, "%s 的值必须是字符串", field);
    }
}
