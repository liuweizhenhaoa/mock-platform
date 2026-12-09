package com.example.mockagent.http;

import com.example.mockagent.AgentConfig;
import com.example.mockagent.MockAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.utility.JavaModule;

import static net.bytebuddy.matcher.ElementMatchers.hasSuperType;
import static net.bytebuddy.matcher.ElementMatchers.isAbstract;
import static net.bytebuddy.matcher.ElementMatchers.isInterface;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

/**
 * Adds outbound HTTP client transformations to the agent builder.
 *
 * <p>No class-presence check is performed: a {@code named(...)} matcher simply never fires when
 * the library is absent, and in Spring Boot fat jars the library lives in a child class loader
 * that the agent's own loader cannot see. Interceptors are reflection-only, so weaving does not
 * create a class-loader leak.</p>
 */
public final class HttpInterceptInstaller {

    private HttpInterceptInstaller() {
    }

    public static AgentBuilder install(AgentBuilder builder, AgentConfig config) {
        if (!config.isHttpIntercept()) {
            MockAgent.log("outbound HTTP intercept disabled by httpIntercept=false");
            return builder;
        }
        if (config.isClientEnabled("resttemplate")) {
            // Weave the concrete request factories, not HttpAccessor. With interceptors
            // configured (for example RestTemplateBuilder.defaultHeader), Spring creates the
            // final request inside InterceptingClientHttpRequestExecution after the interceptor
            // chain has run. Wrapping the factory request means the header/body snapshot at
            // execute() already contains those factory-level mutations.
            builder = transform(builder,
                    restTemplateFactoryMatcher(),
                    named("createRequest").and(takesArguments(2)),
                    RestTemplateInterceptor.class);
        }
        if (config.isClientEnabled("okhttp")) {
            // Installed separately with REDEFINE: OkHttpClient contains a Kotlin synthetic method
            // whose name ("-deprecated_dispatcher") is not a Java identifier, which ByteBuddy
            // rejects while rebasing. Advice needs no format changes, so REDEFINE is sufficient.
            // See installOkHttp below.
        }
        if (config.isClientEnabled("apache4")) {
            builder = transform(builder,
                    namedOneOf("org.apache.http.impl.client.InternalHttpClient",
                            "org.apache.http.impl.client.MinimalHttpClient"),
                    named("doExecute").and(takesArguments(3)),
                    Apache4Interceptor.class);
        }
        if (config.isClientEnabled("apache5")) {
            builder = transform(builder,
                    namedOneOf("org.apache.hc.client5.http.impl.classic.InternalHttpClient",
                            "org.apache.hc.client5.http.impl.classic.MinimalHttpClient"),
                    named("doExecute").and(takesArguments(3)),
                    Apache5Interceptor.class);
        }
        if (config.isClientEnabled("feign")) {
            // Any concrete feign.Client implementation, not just the built-in Default client.
            // Custom clients on OkHttp/Apache are also covered by their own interceptors; the
            // local matcher decides once and a hit short-circuits the delegate.
            builder = transform(builder,
                    feignClientMatcher(),
                    named("execute").and(takesArguments(2)),
                    FeignInterceptor.class);
        }
        if (config.isClientEnabled("webclient")) {
            // The default ExchangeFunction is the last stable point before WebClient opens a
            // connection, and it still carries headers plus the body inserter. Match the class
            // rather than the interface so user filters/wrappers are not matched twice.
            builder = transform(builder,
                    named("org.springframework.web.reactive.function.client.ExchangeFunctions$DefaultExchangeFunction"),
                    named("exchange").and(takesArguments(1)),
                    WebClientInterceptor.class);
        }
        MockAgent.log("outbound HTTP intercept clients: " + config.getHttpInterceptClients());
        return builder;
    }

    /**
     * Installs OkHttp instrumentation in a second AgentBuilder that uses {@code REDEFINE}.
     *
     * <p>{@code OkHttpClient} contains a Kotlin synthetic method whose name is not a Java
     * identifier; ByteBuddy refuses to rebase such a class. Advice only rewrites the existing
     * method body, so redefinition is enough and keeps the class format unchanged.</p>
     */
    public static void installOkHttp(AgentConfig config,
                                     java.lang.instrument.Instrumentation instrumentation) {
        if (!config.isHttpIntercept() || !config.isClientEnabled("okhttp")) {
            return;
        }
        new AgentBuilder.Default(new net.bytebuddy.ByteBuddy()
                .with(net.bytebuddy.dynamic.scaffold.TypeValidation.DISABLED))
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .with(AgentBuilder.TypeStrategy.Default.REDEFINE)
                .ignore(nameStartsWith("net.bytebuddy.")
                        .or(nameStartsWith("com.example.mockagent."))
                        .or(nameStartsWith("com.fasterxml.jackson.")))
                .type(named("okhttp3.OkHttpClient"))
                .transform((builder, typeDescription, classLoader, javaModule, protectionDomain) ->
                        builder.visit(Advice.to(OkHttpAdvice.class)
                                .on(named("newCall").and(takesArguments(1)))))
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(TypeDescription typeDescription,
                                                 ClassLoader classLoader,
                                                 JavaModule module,
                                                 boolean loaded,
                                                 DynamicType dynamicType) {
                        MockAgent.log("woven okhttp3.OkHttpClient#newCall");
                    }

                    @Override
                    public void onError(String typeName, ClassLoader classLoader,
                                        JavaModule module, boolean loaded, Throwable throwable) {
                        MockAgent.log("okhttp instrumentation failed for " + typeName + ": "
                                + throwable);
                    }
                })
                .installOn(instrumentation);
    }

    /**
     * Concrete Spring request factories. {@code InterceptingClientHttpRequestFactory} is
     * deliberately excluded: it must run the application's interceptors before we decide.
     */
    static ElementMatcher.Junction<TypeDescription> restTemplateFactoryMatcher() {
        return hasSuperType(named("org.springframework.http.client.ClientHttpRequestFactory"))
                .and(not(isInterface()))
                .and(not(isAbstract()))
                .and(not(named("org.springframework.http.client.InterceptingClientHttpRequestFactory")));
    }

    /**
     * Any concrete implementation of {@code feign.Client}. The interface itself and abstract
     * bases are skipped; only classes with a concrete {@code execute(Request, Options)} matter.
     */
    static ElementMatcher.Junction<TypeDescription> feignClientMatcher() {
        return hasSuperType(named("feign.Client")).and(not(isInterface())).and(not(isAbstract()));
    }

    private static AgentBuilder transform(AgentBuilder builder,
                                          ElementMatcher.Junction<TypeDescription> type,
                                          ElementMatcher.Junction<MethodDescription> method,
                                          Class<?> interceptor) {
        return builder.type(type).transform((dynamicBuilder, typeDescription, classLoader,
                                             javaModule, protectionDomain) ->
                dynamicBuilder.method(method).intercept(MethodDelegation.to(interceptor)));
    }
}
