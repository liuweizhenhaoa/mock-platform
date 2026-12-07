package com.example.mockagent;

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class MockAgent {

    private static final Set<String> INSTRUMENTED_CLASSES = ConcurrentHashMap.newKeySet();
    private static volatile Map<String, Set<String>> annotationMethods = Map.of();

    private MockAgent() {
    }

    public static void premain(String agentArgs, Instrumentation instrumentation) {
        log("starting, args: " + agentArgs);
        AgentConfig config = AgentConfig.parse(agentArgs);
        // Start heartbeat before fetching rules so an unreachable platform only delays this
        // daemon thread, never premain / business startup.
        AgentStatusReporter.start(config);
        RuleRegistry.loadWithRetry(config);

        AnnotationScanner.ScanResult scanResult = AnnotationScanner.scan();
        annotationMethods = scanResult.methodsByClass();

        Set<String> classNames = new LinkedHashSet<>(RuleRegistry.classNames());
        classNames.addAll(scanResult.methodsByClass().keySet());
        if (classNames.isEmpty()) {
            log("no method rules or @Mock annotations found, skipping class transformation");
            return;
        }

        try {
            new AgentBuilder.Default()
                    .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                    .ignore(ElementMatchers.nameStartsWith("net.bytebuddy.")
                            .or(ElementMatchers.nameStartsWith("com.example.mockagent."))
                            .or(ElementMatchers.nameStartsWith("com.fasterxml.jackson.")))
                    .with(new AgentBuilder.Listener.Adapter() {
                        @Override
                        public void onTransformation(TypeDescription typeDescription,
                                                     ClassLoader classLoader,
                                                     JavaModule module,
                                                     boolean loaded,
                                                     DynamicType dynamicType) {
                            INSTRUMENTED_CLASSES.add(typeDescription.getName());
                            AgentStatusReporter.setInstrumentedClasses(INSTRUMENTED_CLASSES.size());
                        }
                    })
                    .type(ElementMatchers.namedOneOf(classNames.toArray(String[]::new)))
                    .transform(new RuleTransformer())
                    .installOn(instrumentation);
            RuleRegistry.startRefreshThread();
            log("installed on classes " + classNames);
            // Annotation drafts are reported after weaving so confirming one on the platform can
            // take effect on the next rule refresh without restarting the business JVM.
            AnnotationReporter.start(config, scanResult);
            // Validate after installation so class loading for validation cannot precede weaving.
            RuleRegistry.validateAndReport();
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
            Set<String> methods = new LinkedHashSet<>(RuleRegistry.methodNames(className));
            methods.addAll(annotationMethods.getOrDefault(className, Set.of()));
            for (String methodName : methods) {
                log("weaving " + className + "#" + methodName);
                builder = builder.method(ElementMatchers.named(methodName))
                        .intercept(MethodDelegation.to(MockMethodInterceptor.class));
            }
            return builder;
        }
    }
}
