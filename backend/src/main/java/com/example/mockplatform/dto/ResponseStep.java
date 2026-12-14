package com.example.mockplatform.dto;

import com.example.mockplatform.common.json.LenientStringListMapDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Map;

/**
 * One response in a sequence. Null fields fall back to the rule's own status code, content type,
 * response body or delay, which keeps hand-written documents short.
 */
public record ResponseStep(
        Integer statusCode,
        String contentType,
        String responseBody,
        @JsonDeserialize(using = LenientStringListMapDeserializer.class)
        Map<String, List<String>> responseHeaders,
        Integer delayMs
) {
}
