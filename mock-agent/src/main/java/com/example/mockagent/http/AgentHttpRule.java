package com.example.mockagent.http;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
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
    private List<BodyCondition> matchBody;
    private List<MatchCondition> matchConditions;
    private Integer priority;

    /** Optional operator condition over header/query/body; mirrors the platform DTO. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MatchCondition {
        private String source;
        private String field;
        private String operator;
        private JsonNode value;

        public String getSource() {
            return source;
        }

        public void setSource(String source) {
            this.source = source;
        }

        public String getField() {
            return field;
        }

        public void setField(String field) {
            this.field = field;
        }

        public String getOperator() {
            return operator;
        }

        public void setOperator(String operator) {
            this.operator = operator;
        }

        public JsonNode getValue() {
            return value;
        }

        public void setValue(JsonNode value) {
            this.value = value;
        }
    }

    /** JSON body field condition used by the legacy matchBody field. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BodyCondition {
        private String path;
        private String operator;
        private JsonNode value;

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path;
        }

        public String getOperator() {
            return operator;
        }

        public void setOperator(String operator) {
            this.operator = operator;
        }

        public JsonNode getValue() {
            return value;
        }

        public void setValue(JsonNode value) {
            this.value = value;
        }
    }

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

    public List<BodyCondition> getMatchBody() {
        return matchBody;
    }

    public void setMatchBody(List<BodyCondition> matchBody) {
        this.matchBody = matchBody;
    }

    public List<MatchCondition> getMatchConditions() {
        return matchConditions;
    }

    public void setMatchConditions(List<MatchCondition> matchConditions) {
        this.matchConditions = matchConditions;
    }

    public Integer getPriority() {
        return priority;
    }

    public void setPriority(Integer priority) {
        this.priority = priority;
    }
}
