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
        start(AgentConfig.parse(agentArgs), instrumentation);
    }

    /**
     * Starts the agent from an already parsed configuration.
     *
     * <p>Package-private for tests. A disabled agent returns before any thread, rule fetch,
     * annotation report or bytecode transformation: {@code enabled=false} is a true no-op. An
     * enabled agent validates its registration configuration first, so an empty base_url fails
     * loudly instead of silently reporting nowhere.</p>
     */
    static void start(AgentConfig config, Instrumentation instrumentation) {
        log("starting, config: " + config);
        if (!config.isEnabled()) {
            log("disabled by enabled=false, no heartbeat, rules or annotations will be reported");
            return;
        }
        config.validate();
        com.example.mockagent.record.RecordingRuntime.configure(config);
        // Start heartbeat before fetching rules so an unreachable platform only delays this
        // daemon thread, never premain / business startup.
        AgentStatusReporter.start(config);
        RuleRegistry.loadWithRetry(config);
        com.example.mockagent.http.HttpForwarder.configure(config);
        com.example.mockagent.http.HttpRuleRegistry.loadWithRetry(config);

        AnnotationScanner.ScanResult scanResult = AnnotationScanner.scan();
        annotationMethods = scanResult.methodsByClass();

        Set<String> classNames = new LinkedHashSet<>(RuleRegistry.classNames());
        classNames.addAll(scanResult.methodsByClass().keySet());
        if (classNames.isEmpty() && !config.isHttpIntercept()
                && !com.example.mockagent.record.RecordingRuntime.isLocalEnabled()) {
            log("no method rules, @Mock annotations or outbound HTTP intercept to install");
            return;
        }

        try {
            AgentBuilder builder = new AgentBuilder.Default()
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

                        @Override
                        public void onError(String typeName, ClassLoader classLoader,
                                            JavaModule module, boolean loaded, Throwable throwable) {
                            log("instrumentation failed for " + typeName + ": " + throwable);
                        }
                    });
            if (!classNames.isEmpty()) {
                builder = builder.type(ElementMatchers.namedOneOf(classNames.toArray(String[]::new)))
                        .transform(new RuleTransformer());
            }
            builder = com.example.mockagent.http.HttpInterceptInstaller.install(builder, config);
            builder.installOn(instrumentation);
            com.example.mockagent.http.HttpInterceptInstaller.installOkHttp(config, instrumentation);
            RuleRegistry.startRefreshThread();
            log("installed (method classes " + classNames.size() + ")");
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

    public static void log(String message) {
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
