package com.example.mockagent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Method mocks must be disabled in production before any stale rule can be applied. */
class MethodProductionGateTest {

    private HttpTestSupport env;

    @BeforeEach
    void setUp() throws Exception {
        env = new HttpTestSupport();
    }

    @AfterEach
    void tearDown() {
        RuleRegistry.setRules(List.of());
        MockGate.resetForTests();
        env.close();
    }

    @Test
    void productionVerdictDropsCachedMethodRules() throws Exception {
        env.methodRulesJson = "[{\"ruleId\":1,\"className\":\"java.lang.String\","
                + "\"methodName\":\"length\",\"returnJson\":\"1\"}]";
        env.mockAllowed = false;
        env.mockReason = "PRODUCTION_ENVIRONMENT";
        RuleRegistry.setRules(List.of(staleRule()));

        RuleRegistry.FetchResult result = RuleRegistry.fetchResult(env.config("prod"));
        assertThat(result.allowed()).isFalse();
        RuleRegistry.apply(result);

        assertThat(RuleRegistry.getRules()).isEmpty();
        assertThat(MockGate.isAllowed()).isFalse();
        assertThat(MockGate.reason()).isEqualTo("PRODUCTION_ENVIRONMENT");
    }

    @Test
    void productionEnvCodeIsTheFallbackForOldPlatforms() throws Exception {
        env.announceAllowed = false;
        env.methodRulesJson = "[{\"ruleId\":1,\"className\":\"java.lang.String\","
                + "\"methodName\":\"length\",\"returnJson\":\"1\"}]";

        RuleRegistry.FetchResult result = RuleRegistry.fetchResult(env.config("production"));
        assertThat(result.allowed()).isFalse();
        RuleRegistry.apply(result);

        assertThat(RuleRegistry.getRules()).isEmpty();
        assertThat(MockGate.isAllowed()).isFalse();
    }

    @Test
    void nonProductionEnvironmentsStillLoadRules() throws Exception {
        env.methodRulesJson = "[{\"ruleId\":1,\"className\":\"java.lang.String\","
                + "\"methodName\":\"length\",\"returnJson\":\"1\"}]";

        RuleRegistry.FetchResult result = RuleRegistry.fetchResult(env.config("dev"));
        assertThat(result.allowed()).isTrue();
        RuleRegistry.apply(result);

        assertThat(RuleRegistry.getRules()).hasSize(1);
        assertThat(MockGate.isAllowed()).isTrue();
    }

    private MethodRule staleRule() {
        MethodRule rule = new MethodRule();
        rule.setRuleId(9L);
        rule.setClassName("java.lang.String");
        rule.setMethodName("length");
        rule.setReturnJson("1");
        return rule;
    }
}
