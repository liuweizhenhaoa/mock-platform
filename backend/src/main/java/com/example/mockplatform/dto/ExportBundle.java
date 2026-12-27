package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Portable project configuration. Contains no credentials (agent/mock tokens), ownership or
 * audit fields, and no runtime data (cache entries, messages, logs).
 */
public record ExportBundle(
        int schemaVersion,
        String exportedAt,
        String platformVersion,
        ProjectData project
) {
    public static final int CURRENT_SCHEMA_VERSION = 2;

    public record ProjectData(
            String code,
            String name,
            String description,
            List<EnvironmentData> environments,
            List<HttpRuleData> httpRules,
            List<MethodRuleData> methodRules,
            List<MqTopicData> mqTopics
    ) {
    }

    public record EnvironmentData(
            String code,
            String name,
            String description,
            boolean isDefault,
            /** Effective production flag; null in old packs means "derive from the code". */
            Boolean production
    ) {
    }

    public record HttpRuleData(
            String environment,
            String name,
            String path,
            String method,
            /** Optional outbound target service; absent in packs exported before this field. */
            String targetHost,
            Map<String, String> matchHeaders,
            Map<String, String> matchQuery,
            String bodyMatchType,
            String bodyMatchValue,
            Map<String, List<String>> responseHeaders,
            int statusCode,
            String contentType,
            String responseBody,
            int delayMs,
            int priority,
            boolean enabled,
            /** Source IP/CIDR list; blank means any caller. Absent in schemaVersion 1 packs. */
            String sourceIps,
            /** Optional JSON body field conditions; absent in packs exported before this field. */
            List<BodyCondition> matchBody,
            /** Optional header/query/body operator conditions; absent in older packs. */
            List<MatchCondition> matchConditions,
            /** Optional 超时/断连 injection; absent in packs exported before this field. */
            FaultInjection faultInjection,
            /**
             * Optional stateful response sequence (mode + steps with per-step delayMs / weight);
             * absent in packs exported before this field, which import as "no sequence" unchanged.
             */
            ResponseSequence responseSequence
    ) {
    }

    public record MethodRuleData(
            String environment,
            String className,
            String methodName,
            String argMatchType,
            String argMatchValue,
            String returnJson,
            int priority,
            boolean enabled,
            /** Target IP/CIDR list; blank means any agent host. Absent in schemaVersion 1 packs. */
            String targetIps,
            /** Target logical agent ids; blank means every agent in the environment. */
            String targetAgentIds,
            /** MANUAL / ANNOTATION; absent in packs exported before annotation fidelity. */
            String source,
            /** Annotation reporter identity; preserved for annotation and conflict-linked rules. */
            String agentId,
            /** Canonical comma-separated parameter types; distinguishes overloaded methods. */
            String paramTypes,
            String methodSignature,
            String returnType,
            String annotationState,
            Boolean annotationConfirmed,
            Boolean annotationValueProvided,
            String annotationKey,
            String lastReportedAt,
            String orphanedAt
    ) {
    }

    public record MqTopicData(
            String name,
            String description,
            List<MqRuleData> rules
    ) {
    }

    public record MqRuleData(
            String name,
            String matchType,
            String matchValue,
            String replyBody,
            int delayMs,
            boolean enabled,
            /** Environment code; older packs omit it and import into the default environment. */
            String environment
    ) {
    }
}
