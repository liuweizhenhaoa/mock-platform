package com.example.mockagent;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import java.lang.reflect.Method;
import java.util.concurrent.Callable;

public final class MockMethodInterceptor {

    private MockMethodInterceptor() {
    }

    @RuntimeType
    public static Object intercept(@Origin Method method,
                                   @AllArguments Object[] args,
                                   @SuperCall Callable<?> original) throws Exception {
        // Production gate: never mock, even if a stale rule is still in memory.
        if (!MockGate.isAllowed()) {
            return original.call();
        }
        long startedAt = System.nanoTime();
        RuleRegistry.MatchOutcome outcome = RuleRegistry.matchOutcome(method, args);
        MethodRule rule = outcome.rule();
        if (rule == null) {
            RuleRegistry.reportMiss(method, args, null, outcome.missReason(), elapsedMs(startedAt));
            return original.call();
        }
        Object value;
        try {
            value = RuleRegistry.convert(rule.getReturnJson(), method.getReturnType());
        } catch (Exception e) {
            long durationMs = elapsedMs(startedAt);
            RuleRegistry.reportMiss(method, args, rule, "CONVERSION_FAILED", durationMs);
            MockAgent.log("return JSON conversion failed for " + method + ": " + e.getMessage()
                    + " (falling back to real method)");
            return original.call();
        }
        long durationMs = elapsedMs(startedAt);
        MockAgent.log("mock hit " + method.getDeclaringClass().getSimpleName() + "#" + method.getName()
                + " rule=" + rule.getRuleId());
        RuleRegistry.reportHit(rule, method, args, value, durationMs);
        return value;
    }

    private static long elapsedMs(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }
}
