package com.example.mockagent;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.Set;

public final class MockAgent {

    private MockAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        log("starting, args: " + agentArgs);
        AgentConfig config = AgentConfig.parse(agentArgs);
        RuleRegistry.loadWithRetry(config);

        Set<String> classNames = RuleRegistry.classNames();
        if (classNames.isEmpty()) {
            log("no method rules loaded, skipping class transformation");
            return;
        }

        try {
            new AgentBuilder.Default()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .ignore(ElementMatchers.nameStartsWith("net.bytebuddy.")
                            .or(ElementMatchers.nameStartsWith("com.example.mockagent."))
                            .or(ElementMatchers.nameStartsWith("com.fasterxml.jackson.")))
                    .type(ElementMatchers.namedOneOf(classNames.toArray(String[]::new)))
                    .transform(new RuleTransformer())
                    .installOn(instrumentation);
            RuleRegistry.startRefreshThread();
            log("installed on classes " + classNames);
        } catch (Throwable t) {
            log("failed to install agent: " + t);
            t.printStackTrace();
        }
    }

    static void log(String message) {
        System.err.println("[mock-agent] " + message);
    }

    private static final class RuleTransformer implements AgentBuilder.Transformer {

        @Override
        public DynamicType.Builder<?> transform(DynamicType.Builder<?> builder,
                                                TypeDescription typeDescription,
                                                ClassLoader classLoader,
                                                JavaModule module,
                                                ProtectionDomain protectionDomain) {
            String className = typeDescription.getName();
            for (String methodName : RuleRegistry.methodNames(className)) {
                log("weaving " + className + "#" + methodName);
                builder = builder.method(ElementMatchers.named(methodName))
                        .intercept(MethodDelegation.to(MockMethodInterceptor.class));
            }
            return builder;
        }
    }
}
