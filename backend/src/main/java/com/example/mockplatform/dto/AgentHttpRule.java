package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Matching-relevant slice of an HTTP rule delivered to a Java agent. The agent only needs to
 * decide whether an outbound request is intercepted; the platform performs the actual response
 * selection, so response fields are deliberately not sent.
 */
public record AgentHttpRule(
        Long ruleId,
        String name,
        /** Downstream host (or host:port); never blank for delivered rules. */
        String targetHost,
        String path,
        String method,
        Map<String, String> matchHeaders,
        Map<String, String> matchQuery,
        String bodyMatchType,
        String bodyMatchValue,
        List<BodyCondition> matchBody,
        /** Optional header/query/body operator conditions; all ANDed with the other matchers. */
        List<MatchCondition> matchConditions,
        Integer priority
) {
}
