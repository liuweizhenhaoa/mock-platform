package com.example.mockplatform.dto;

import com.example.mockplatform.common.json.LenientStringListMapDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.util.List;
import java.util.Map;

/**
 * One response in a sequence. Null fields fall back to the rule's own status code, content type,
 * response body or delay, which keeps hand-written documents short. {@code weight} is only read by
 * the {@code random} sequence mode; null counts as 1 so sequential documents stay unchanged.
 *
 * <p>{@code faultInjection} follows the same "null inherits" convention: a null (or blank-mode)
 * step fault uses the rule-level fault, an explicit {@code none} step answers normally even while
 * the rule itself is faulted, and {@code timeout}/{@code reset} replace the rule's fault for that
 * step only.</p>
 */
public record ResponseStep(
        Integer statusCode,
        String contentType,
        String responseBody,
        @JsonDeserialize(using = LenientStringListMapDeserializer.class)
        Map<String, List<String>> responseHeaders,
        Integer delayMs,
        Integer weight,
        FaultInjection faultInjection
) {

    /** Convenience constructor for sequential steps; weight and step fault stay null. */
    public ResponseStep(Integer statusCode, String contentType, String responseBody,
                        Map<String, List<String>> responseHeaders, Integer delayMs) {
        this(statusCode, contentType, responseBody, responseHeaders, delayMs, null, null);
    }

    /** Convenience constructor without a step fault; only the weight is set explicitly. */
    public ResponseStep(Integer statusCode, String contentType, String responseBody,
                        Map<String, List<String>> responseHeaders, Integer delayMs, Integer weight) {
        this(statusCode, contentType, responseBody, responseHeaders, delayMs, weight, null);
    }
}
