package com.example.mockagent;

import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.matcher.ElementMatchers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for private method targets through the real Byte Buddy transformer and
 * {@link MockMethodInterceptor}. The fixture is loaded only after the transformer is installed.
 */
class PrivateMethodMockTest {

    private static final String TARGET_CLASS = "com.example.mockfixture.PrivateMethodTarget";

    private HttpTestSupport env;

    @BeforeEach
    void setUp() throws Exception {
        env = new HttpTestSupport();
        RuleRegistry.configure(env.config("dev"));
        MockGate.resetForTests();
    }

    @AfterEach
    void tearDown() {
        RuleRegistry.setRules(List.of());
        MockGate.resetForTests();
        env.close();
    }

    @Test
    void privateInstanceAndStaticMethodsAreMockedAndFallBackToRealMethod() throws Exception {
        RuleRegistry.setRules(List.of(
                rule(1L, "privateInstance", "EQUALS", "mock-instance", "\"MOCKED_INSTANCE\""),
                rule(2L, "privateStatic", "EQUALS", "[\"mock-static\",2]", "\"MOCKED_STATIC\""),
                rule(3L, "privateWithArgs", "EQUALS", "[\"alice\",3]", "\"MOCKED_ARGS\"")
        ));

        installTransformer();

        Class<?> target = Class.forName(TARGET_CLASS);
        assertThat(RuleValidator.validate(RuleRegistry.getRules()))
                .allSatisfy(status -> assertThat(status.status()).isEqualTo("LOADED"));
        Object instance = target.getDeclaredConstructor().newInstance();

        assertThat(invoke(target, instance, "privateInstance",
                new Class<?>[]{String.class}, "mock-instance"))
                .isEqualTo("MOCKED_INSTANCE");
        assertThat(invoke(target, instance, "privateInstance",
                new Class<?>[]{String.class}, "real-instance"))
                .isEqualTo("real-instance:real-instance");

        assertThat(invoke(target, null, "privateStatic",
                new Class<?>[]{String.class, int.class}, "mock-static", 2))
                .isEqualTo("MOCKED_STATIC");
        assertThat(invoke(target, null, "privateStatic",
                new Class<?>[]{String.class, int.class}, "real-static", 9))
                .isEqualTo("real-static:real-static:9");

        assertThat(invoke(target, instance, "privateWithArgs",
                new Class<?>[]{String.class, int.class}, "alice", 3))
                .isEqualTo("MOCKED_ARGS");
        assertThat(invoke(target, instance, "privateWithArgs",
                new Class<?>[]{String.class, int.class}, "bob", 3))
                .isEqualTo("real-args:bob:3");
    }

    private void installTransformer() {
        new AgentBuilder.Default()
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .ignore(ElementMatchers.nameStartsWith("net.bytebuddy.")
                        .or(ElementMatchers.nameStartsWith("com.example.mockagent."))
                        .or(ElementMatchers.nameStartsWith("com.fasterxml.jackson.")))
                .type(ElementMatchers.named(TARGET_CLASS))
                .transform(new MockAgent.RuleTransformer())
                .installOn(ByteBuddyAgent.install());
    }

    private static MethodRule rule(long id, String methodName, String matchType,
                                   String matchValue, String returnJson) {
        MethodRule rule = new MethodRule();
        rule.setRuleId(id);
        rule.setName("private method rule " + methodName);
        rule.setClassName(TARGET_CLASS);
        rule.setMethodName(methodName);
        rule.setArgMatchType(matchType);
        rule.setArgMatchValue(matchValue);
        rule.setReturnJson(returnJson);
        return rule;
    }

    private static Object invoke(Class<?> target, Object instance, String methodName,
                                 Class<?>[] parameterTypes, Object... args) throws Exception {
        Method method = target.getDeclaredMethod(methodName, parameterTypes);
        method.setAccessible(true);
        return method.invoke(instance, args);
    }
}
