package com.example.mockagent;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class MethodRule {

    private Long ruleId;
    private String name;
    private String className;
    private String methodName;
    private String paramTypes;
    private String argMatchType;
    private String argMatchValue;
    private String returnJson;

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

    public String getClassName() {
        return className;
    }

    public void setClassName(String className) {
        this.className = className;
    }

    public String getMethodName() {
        return methodName;
    }

    public void setMethodName(String methodName) {
        this.methodName = methodName;
    }

    public String getParamTypes() {
        return paramTypes;
    }

    public void setParamTypes(String paramTypes) {
        this.paramTypes = paramTypes;
    }

    public String getArgMatchType() {
        return argMatchType;
    }

    public void setArgMatchType(String argMatchType) {
        this.argMatchType = argMatchType;
    }

    public String getArgMatchValue() {
        return argMatchValue;
    }

    public void setArgMatchValue(String argMatchValue) {
        this.argMatchValue = argMatchValue;
    }

    public String getReturnJson() {
        return returnJson;
    }

    public void setReturnJson(String returnJson) {
        this.returnJson = returnJson;
    }
}
