package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import java.lang.reflect.Method;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Feign interception at any concrete {@code feign.Client.execute(Request, Options)}.
 *
 * <p>The installer matches every implementation, not just Feign's built-in {@code Client.Default}:
 * custom clients, clients delegating to OkHttp/Apache and decorators all reach {@code execute}.
 * A local hit short-circuits the delegate, so a Feign client that wraps another instrumented
 * transport does not perform a second platform call. Requests whose URI is the platform origin
 * itself are always passed through, which makes recursion impossible even when an application
 * uses a Feign client to call the mock platform directly.</p>
 */
public final class FeignInterceptor {

    private FeignInterceptor() {
    }

    @RuntimeType
    public static Object execute(@AllArguments Object[] args,
                                 @SuperCall Callable<?> original) throws Throwable {
        if (!HttpForwarder.active() || args == null || args.length < 1 || args[0] == null) {
            return original.call();
        }
        Object request = args[0];
        try {
            ClassLoader loader = request.getClass().getClassLoader();
            Class<?> requestClass = Class.forName("feign.Request", false, loader);
            String method = String.valueOf(requestClass.getMethod("method").invoke(request));
            String url = (String) requestClass.getMethod("url").invoke(request);
            URI uri = URI.create(url);
            if (HttpForwarder.isPlatformUri(uri)) {
                return original.call();
            }
            Map<String, List<String>> headers = headersOf(request, requestClass);
            byte[] body = (byte[]) requestClass.getMethod("body").invoke(request);

            HttpForwarder.ForwardedResponse mock = HttpForwarder.forward(
                    new HttpForwarder.Request(method, uri, headers, body));
            if (mock == null) {
                return original.call();
            }
            return mockResponse(loader, request, mock);
        } catch (Throwable t) {
            com.example.mockagent.MockAgent.log(
                    "[http-intercept/feign] match failed, passing through: " + t);
            return original.call();
        }
    }

    private static Map<String, List<String>> headersOf(Object request, Class<?> requestClass)
            throws Exception {
        Map<String, List<String>> result = new LinkedHashMap<>();
        Object raw = requestClass.getMethod("headers").invoke(request);
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String name)) {
                    continue;
                }
                List<String> values = new ArrayList<>();
                if (entry.getValue() instanceof Collection<?> collection) {
                    for (Object value : collection) {
                        values.add(String.valueOf(value));
                    }
                }
                result.put(name, values);
            }
        }
        return result;
    }

    private static Object mockResponse(ClassLoader loader, Object request,
                                       HttpForwarder.ForwardedResponse mock) throws Exception {
        Class<?> responseClass = Class.forName("feign.Response", false, loader);
        Class<?> builderClass = Class.forName("feign.Response$Builder", false, loader);
        Class<?> requestClass = Class.forName("feign.Request", false, loader);
        Object builder = responseClass.getMethod("builder").invoke(null);
        builderClass.getMethod("status", int.class).invoke(builder, mock.status());
        builderClass.getMethod("reason", String.class).invoke(builder, mock.reason());
        Map<String, Collection<String>> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> entry : mock.headers().entrySet()) {
            headers.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        builderClass.getMethod("headers", Map.class).invoke(builder, headers);
        builderClass.getMethod("request", requestClass).invoke(builder, request);
        builderClass.getMethod("body", byte[].class)
                .invoke(builder, mock.body() == null ? new byte[0] : mock.body());
        return builderClass.getMethod("build").invoke(builder);
    }
}
