package com.example.mockplatform.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Component
public class JsonSupport {

    private static final TypeReference<LinkedHashMap<String, String>> STRING_MAP = new TypeReference<>() {
    };
    private static final TypeReference<LinkedHashMap<String, List<String>>> STRING_LIST_MAP =
            new TypeReference<>() {
            };

    private final ObjectMapper objectMapper;

    public JsonSupport(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String write(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Unable to serialize value to JSON: " + e.getOriginalMessage());
        }
    }

    public <T> List<T> readList(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readerForListOf(type).readValue(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON list: " + e.getOriginalMessage());
        }
    }

    public Map<String, String> readStringMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, STRING_MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON object: " + e.getOriginalMessage());
        }
    }

    public Map<String, List<String>> readStringListMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, STRING_LIST_MAP);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON header map: " + e.getOriginalMessage());
        }
    }

    /** Generic typed read for persisted JSON blobs (e.g. the batch undo ledger payload). */
    public <T> T read(String json, TypeReference<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON for " + type.getType()
                    + ": " + e.getOriginalMessage());
        }
    }

    public void requireValidJson(String json, String fieldName) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        if (readTreeStrictOrNull(json) == null) {
            throw new IllegalArgumentException(fieldName + " must be valid JSON");
        }
    }

    /**
     * Strictly parses one JSON value. Returns null for malformed input or trailing tokens,
     * which callers translate into BODY_INVALID / validation errors.
     */
    public JsonNode readTreeStrictOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(json);
        } catch (Exception e) {
            return null;
        }
    }
}
