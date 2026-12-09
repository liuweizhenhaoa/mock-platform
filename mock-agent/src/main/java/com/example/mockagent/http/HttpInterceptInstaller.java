package com.example.mockagent.http;

import com.example.mockagent.AgentConfig;
import com.example.mockagent.MockAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.MethodDelegation;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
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
            // createRequest is declared on HttpAccessor (the common base of RestTemplate), not
            // on RestTemplate itself; weaving the base covers every RestTemplate subclass.
            builder = transform(builder,
                    named("org.springframework.http.client.support.HttpAccessor"),
                    named("createRequest").and(takesArguments(2)),
                    RestTemplateInterceptor.class);
        }
        if (config.isClientEnabled("okhttp")) {
            builder = transform(builder,
                    namedOneOf("okhttp3.OkHttpClient"),
                    named("newCall").and(takesArguments(1)),
                    OkHttpInterceptor.class);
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
            builder = transform(builder,
                    named("feign.Client$Default"),
                    named("execute").and(takesArguments(2)),
                    FeignInterceptor.class);
        }
        MockAgent.log("outbound HTTP intercept clients: " + config.getHttpInterceptClients());
        return builder;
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
