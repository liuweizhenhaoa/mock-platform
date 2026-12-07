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
        MethodRule rule = RuleRegistry.match(method, args);
        if (rule == null) {
            return original.call();
        }
        Object value;
        try {
            value = RuleRegistry.convert(rule.getReturnJson(), method.getReturnType());
        } catch (Exception e) {
            MockAgent.log("return JSON conversion failed for " + method + ": " + e.getMessage()
                    + " (falling back to real method)");
            return original.call();
        }
        MockAgent.log("mock hit " + method.getDeclaringClass().getSimpleName() + "#" + method.getName()
                + " rule=" + rule.getRuleId());
        RuleRegistry.reportHit(rule, method, args, value);
        return value;
    }
}
