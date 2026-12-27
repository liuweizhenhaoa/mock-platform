package com.example.mockplatform.dto;

import com.example.mockplatform.common.json.LenientStringListMapDeserializer;
import com.example.mockplatform.common.json.LenientStringMapDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record HttpRuleRequest(
        @NotBlank @Size(max = 128) String name,
        @NotBlank @Size(max = 512) String path,
        @NotBlank @Size(max = 16) String method,
        @JsonDeserialize(using = LenientStringMapDeserializer.class)
        Map<String, String> matchHeaders,
        @JsonDeserialize(using = LenientStringMapDeserializer.class)
        Map<String, String> matchQuery,
        @Size(max = 16) String bodyMatchType,
        @Size(max = 1048576) String bodyMatchValue,
        @Min(100) @Max(599) Integer statusCode,
        @Size(max = 128) String contentType,
        String responseBody,
        @JsonDeserialize(using = LenientStringListMapDeserializer.class)
        Map<String, List<String>> responseHeaders,
        @Min(0) @Max(60000) Integer delayMs,
        Integer priority,
        Boolean enabled,
        Long environmentId,
        Instant expiresAt,
        /** Explicit "permanent" request; when false/absent a new rule defaults to 24h. */
        Boolean permanent,
        /** Single IP, CIDR or comma separated list; blank means any source address. */
        @Size(max = 1024) String sourceIps,
        /**
         * Downstream service intercepted for outbound HTTP calls, as {@code host} or
         * {@code host:port} (a leading {@code *.} wildcard is allowed). Blank/null means the rule
         * is only reachable through the platform's {@code /mock/**} entry.
         */
        @Size(max = 255) String targetHost,
        /**
         * Optional JSON body field conditions, all ANDed with each other and with the other
         * matchers. Null/empty keeps the legacy bodyMatchType behaviour unchanged.
         */
        List<BodyCondition> matchBody,
        /** Optional stateful responses; null keeps the single response above. */
        ResponseSequence responseSequence,
        /**
         * Optional operator conditions over header/query/body (equals, contains, regex,
         * exists...). Null/empty keeps the legacy matchers unchanged; all conditions are ANDed.
         */
        List<MatchCondition> matchConditions,
        /**
         * Optional connection-level failure (超时 / 断连) applied after the rule hits. Null or
         * {@code none} answers normally; slow responses keep using {@code delayMs}.
         */
        FaultInjection faultInjection
) {

    /** Backwards-compatible constructor for callers that do not use fault injection. */
    public HttpRuleRequest(String name, String path, String method,
                           Map<String, String> matchHeaders, Map<String, String> matchQuery,
                           String bodyMatchType, String bodyMatchValue,
                           Integer statusCode, String contentType, String responseBody,
                           Map<String, List<String>> responseHeaders, Integer delayMs,
                           Integer priority, Boolean enabled, Long environmentId, Instant expiresAt,
                           Boolean permanent, String sourceIps, String targetHost,
                           List<BodyCondition> matchBody, ResponseSequence responseSequence,
                           List<MatchCondition> matchConditions) {
        this(name, path, method, matchHeaders, matchQuery, bodyMatchType, bodyMatchValue,
                statusCode, contentType, responseBody, responseHeaders, delayMs, priority,
                enabled, environmentId, expiresAt, permanent, sourceIps, targetHost, matchBody,
                responseSequence, matchConditions, null);
    }

    /** Backwards-compatible constructor for callers that do not use matchConditions. */
    public HttpRuleRequest(String name, String path, String method,
                           Map<String, String> matchHeaders, Map<String, String> matchQuery,
                           String bodyMatchType, String bodyMatchValue,
                           Integer statusCode, String contentType, String responseBody,
                           Map<String, List<String>> responseHeaders, Integer delayMs,
                           Integer priority, Boolean enabled, Long environmentId, Instant expiresAt,
                           Boolean permanent, String sourceIps, String targetHost,
                           List<BodyCondition> matchBody, ResponseSequence responseSequence) {
        this(name, path, method, matchHeaders, matchQuery, bodyMatchType, bodyMatchValue,
                statusCode, contentType, responseBody, responseHeaders, delayMs, priority,
                enabled, environmentId, expiresAt, permanent, sourceIps, targetHost, matchBody,
                responseSequence, null);
    }

    /** Backwards-compatible constructor for callers that do not use response sequences. */
    public HttpRuleRequest(String name, String path, String method,
                           Map<String, String> matchHeaders, Map<String, String> matchQuery,
                           String bodyMatchType, String bodyMatchValue,
                           Integer statusCode, String contentType, String responseBody,
                           Map<String, List<String>> responseHeaders, Integer delayMs,
                           Integer priority, Boolean enabled, Long environmentId, Instant expiresAt,
                           Boolean permanent, String sourceIps, String targetHost,
                           List<BodyCondition> matchBody) {
        this(name, path, method, matchHeaders, matchQuery, bodyMatchType, bodyMatchValue,
                statusCode, contentType, responseBody, responseHeaders, delayMs, priority,
                enabled, environmentId, expiresAt, permanent, sourceIps, targetHost, matchBody,
                null);
    }

    /** Backwards-compatible constructor for callers that use neither matchBody nor a sequence. */
    public HttpRuleRequest(String name, String path, String method,
                           Map<String, String> matchHeaders, Map<String, String> matchQuery,
                           String bodyMatchType, String bodyMatchValue,
                           Integer statusCode, String contentType, String responseBody,
                           Map<String, List<String>> responseHeaders, Integer delayMs,
                           Integer priority, Boolean enabled, Long environmentId, Instant expiresAt,
                           Boolean permanent, String sourceIps, String targetHost) {
        this(name, path, method, matchHeaders, matchQuery, bodyMatchType, bodyMatchValue,
                statusCode, contentType, responseBody, responseHeaders, delayMs, priority,
                enabled, environmentId, expiresAt, permanent, sourceIps, targetHost, null, null);
    }
}
