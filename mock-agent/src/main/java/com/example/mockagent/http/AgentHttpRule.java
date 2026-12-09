package com.example.mockagent.http;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.Map;

/**
 * Outbound HTTP rule as delivered by {@code /api/agent/http-rules}. Mirrors only the fields the
 * agent needs to decide a match; the response payload stays on the platform.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class AgentHttpRule {

    private Long ruleId;
    private String name;
    private String targetHost;
    private String path;
    private String method;
    private Map<String, String> matchHeaders;
    private Map<String, String> matchQuery;
    private String bodyMatchType;
    private String bodyMatchValue;
    private Integer priority;

    public Long getRuleId() {
        return ruleId;
    }

    public void setRuleId(Long ruleId) {
        this.ruleId = ruleId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getTargetHost() {
        return targetHost;
    }

    public void setTargetHost(String targetHost) {
        this.targetHost = targetHost;
    }

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getMethod() {
        return method;
    }

    public void setMethod(String method) {
        this.method = method;
    }

    public Map<String, String> getMatchHeaders() {
        return matchHeaders;
    }

    public void setMatchHeaders(Map<String, String> matchHeaders) {
        this.matchHeaders = matchHeaders;
    }

    public Map<String, String> getMatchQuery() {
        return matchQuery;
    }

    public void setMatchQuery(Map<String, String> matchQuery) {
        this.matchQuery = matchQuery;
    }

    public String getBodyMatchType() {
        return bodyMatchType;
    }

    public void setBodyMatchType(String bodyMatchType) {
        this.bodyMatchType = bodyMatchType;
    }

    public String getBodyMatchValue() {
        return bodyMatchValue;
    }

    public void setBodyMatchValue(String bodyMatchValue) {
        this.bodyMatchValue = bodyMatchValue;
    }

    public Integer getPriority() {
        return priority;
    }

    public void setPriority(Integer priority) {
        this.priority = priority;
    }
}
