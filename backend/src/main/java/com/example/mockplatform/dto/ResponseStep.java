package com.example.mockplatform.dto;

import com.example.mockplatform.common.json.LenientStringListMapDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Map;

/**
 * One response in a sequence. Null fields fall back to the rule's own status code, content type,
 * response body or delay, which keeps hand-written documents short. {@code weight} is only read by
 * the {@code random} sequence mode; null counts as 1 so sequential documents stay unchanged.
 */
public record ResponseStep(
        Integer statusCode,
        String contentType,
        String responseBody,
        @JsonDeserialize(using = LenientStringListMapDeserializer.class)
        Map<String, List<String>> responseHeaders,
        Integer delayMs,
        Integer weight
) {

    /** Convenience constructor for sequential steps; weight stays null (counts as 1). */
    public ResponseStep(Integer statusCode, String contentType, String responseBody,
                        Map<String, List<String>> responseHeaders, Integer delayMs) {
        this(statusCode, contentType, responseBody, responseHeaders, delayMs, null);
    }
}
