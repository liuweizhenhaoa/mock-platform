package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;
import net.bytebuddy.implementation.bind.annotation.This;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * OkHttp 3.x/4.x interception at {@code OkHttpClient.newCall(Request)}.
 *
 * <p>The returned {@code Call} is a proxy: {@code execute()}/{@code enqueue()} consult the local
 * rules first and build an {@code okhttp3.Response} from the platform response on a hit. A miss
 * delegates to the original call unchanged, so connection pools, redirects, timeouts and retry
 * logic stay untouched.</p>
 */
public final class OkHttpInterceptor {

    private static final ExecutorService ASYNC = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "mock-agent-okhttp-callback");
        thread.setDaemon(true);
        return thread;
    });

    private OkHttpInterceptor() {
    }

    @RuntimeType
    public static Object newCall(@This Object client,
                                 @AllArguments Object[] args,
                                 @SuperCall Callable<?> original) throws Exception {
        Object call = original.call();
        return wrapCall(call, args == null || args.length < 1 ? null : args[0]);
    }

    /**
     * Wraps a real {@code Call} returned by {@code newCall}. Shared with {@link OkHttpAdvice},
     * whose final-method advice cannot use MethodDelegation.
     */
    public static Object wrapCall(Object call, Object request) {
        if ((!HttpForwarder.active() && !com.example.mockagent.record.RecordingRuntime.active())
                || request == null || call == null) {
            return call;
        }
        try {
            ClassLoader loader = request.getClass().getClassLoader();
            Class<?> callInterface = Class.forName("okhttp3.Call", false, loader);
            if (!callInterface.isInstance(call)) {
                return call;
            }
            return Proxy.newProxyInstance(loader, new Class<?>[]{callInterface},
                    new MockCall(call, request));
        } catch (Throwable t) {
            warnOnce("unable to wrap OkHttp call: " + t);
            return call;
        }
    }

    private static final class MockCall implements InvocationHandler {

        private final Object delegate;
        private final Object request;

        private MockCall(Object delegate, Object request) {
            this.delegate = delegate;
            this.request = request;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "execute":
                    return execute(proxy);
                case "enqueue":
                    enqueue(proxy, method, args);
                    return null;
                case "clone":
                    Object cloned = delegate(method, args);
                    return wrap(cloned);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "MockAgentCall[" + urlOf(request) + "]";
                default:
                    return delegate(method, args);
            }
        }

        private Object execute(Object proxy) throws Throwable {
            long start = System.nanoTime();
            HttpForwarder.ForwardedResponse mock = decide();
            if (mock == null) {
                Object response = delegate(delegate, "execute");
                record(request, response, start);
                return response;
            }
            return buildResponse(request, mock);
        }

        private void enqueue(Object proxy, Method method, Object[] args) throws Throwable {
            Object callback = args == null || args.length < 1 ? null : args[0];
            long start = System.nanoTime();
            HttpForwarder.ForwardedResponse mock = decide();
            if (mock == null) {
                Object wrappedCallback = wrapCallback(callback, request, start);
                Object[] callArgs = args == null ? new Object[0] : args.clone();
                if (callArgs.length > 0) {
                    callArgs[0] = wrappedCallback;
                }
                delegate(delegate, method.getName(), method.getParameterTypes(), callArgs);
                return;
            }
            Object response = buildResponse(request, mock);
            ASYNC.execute(() -> {
                try {
                    if (Boolean.TRUE.equals(reflective(delegate, "isCanceled"))) {
                        invokeCallback(callback, "onFailure", proxy,
                                new java.io.IOException("Canceled"));
                        return;
                    }
                    invokeCallback(callback, "onResponse", proxy, response);
                } catch (Throwable t) {
                    try {
                        invokeCallback(callback, "onFailure", proxy, t);
                    } catch (Throwable ignored) {
                        // Callback failed on its own; nothing sensible left to do.
                    }
                }
            });
        }

        private Object wrapCallback(Object callback, Object request, long start) {
            if (callback == null || !com.example.mockagent.record.RecordingRuntime.active()) {
                return callback;
            }
            try {
                Class<?> callbackInterface = Class.forName("okhttp3.Callback", false,
                        callback.getClass().getClassLoader());
                if (!callbackInterface.isInstance(callback)) {
                    return callback;
                }
                return Proxy.newProxyInstance(callback.getClass().getClassLoader(),
                        new Class<?>[]{callbackInterface}, (proxy, method, args) -> {
                            if ("onResponse".equals(method.getName()) && args != null
                                    && args.length == 2) {
                                record(request, args[1], start);
                            } else if ("onFailure".equals(method.getName()) && args != null
                                    && args.length == 2) {
                                recordFailure(request, args[1], start);
                            }
                            return invokeQuietly(callback, method, args);
                        });
            } catch (Throwable t) {
                warnOnce("unable to wrap OkHttp callback: " + t);
                return callback;
            }
        }

        private HttpForwarder.ForwardedResponse decide() {
            if (!HttpForwarder.active() || request == null) {
                return null;
            }
            try {
                URI uri = urlOf(request);
                if (HttpForwarder.isPlatformUri(uri)) {
                    return null;
                }
                String method = String.valueOf(reflective(request, "method"));
                Map<String, List<String>> headers = headersOf(request);
                byte[] body = null;
                if (HttpForwarder.needsBody(method, uri, headers)) {
                    body = readBody(request);
                }
                return HttpForwarder.forward(new HttpForwarder.Request(method, uri, headers, body));
            } catch (Throwable t) {
                warnOnce("OkHttp matching failed, passing through: " + t);
                return null;
            }
        }

        private Object wrap(Object call) {
            if (call == null) {
                return null;
            }
            try {
                Class<?> callInterface = Class.forName("okhttp3.Call", false,
                        call.getClass().getClassLoader());
                return Proxy.newProxyInstance(callInterface.getClassLoader(),
                        new Class<?>[]{callInterface}, new MockCall(call, request));
            } catch (Throwable t) {
                return call;
            }
        }

        private Object delegate(Method method, Object[] args) throws Throwable {
            return delegate(delegate, method.getName(), method.getParameterTypes(), args == null ? new Object[0] : args);
        }

        private Object delegate(Object target, String name) throws Throwable {
            return delegate(target, name, new Class<?>[0]);
        }

        private Object delegate(Object target, String name, Class<?>[] types, Object... args) throws Throwable {
            Method method = target.getClass().getMethod(name, types);
            if (!method.canAccess(target)) {
                method.setAccessible(true);
            }
            return method.invoke(target, args);
        }
    }

    private static void record(Object request, Object response, long startNanos) {
        if (!com.example.mockagent.record.RecordingRuntime.active()
                || request == null || response == null) {
            return;
        }
        try {
            int status = ((Number) reflective(response, "code")).intValue();
            Map<String, List<String>> responseHeaders = mapHeaders(reflective(response, "headers"));
            String contentType = contentType(responseHeaders);
            byte[] body = null;
            boolean skipped = false;
            if (invokeQuietly(response, "body") != null) {
                if (isBinary(contentType)) {
                    skipped = true;
                } else {
                    // peekBody buffers at most `limit` bytes without consuming the real body.
                    int limit = com.example.mockagent.record.RecordingRuntime.maxBodyBytes() + 1;
                    Object peek = response.getClass().getMethod("peekBody", long.class)
                            .invoke(response, (long) limit);
                    body = peek == null ? null
                            : (byte[]) peek.getClass().getMethod("bytes").invoke(peek);
                }
            }
            RequestBodyPayload requestBody = requestBody(request);
            Map<String, List<String>> requestHeaders = headersOf(request);
            if (!hasHeader(requestHeaders, "content-type")) {
                // OkHttp adds the body's Content-Type only in BridgeInterceptor, which runs after
                // newCall returns; read it from the body so JSON request bodies get redacted.
                Object requestBodyObject = invokeQuietly(request, "body");
                Object bodyContentType = requestBodyObject == null ? null
                        : invokeQuietly(requestBodyObject, "contentType");
                if (bodyContentType != null) {
                    requestHeaders.put("Content-Type", List.of(String.valueOf(bodyContentType)));
                }
            }
            com.example.mockagent.record.RecordingRuntime.record(
                    String.valueOf(reflective(request, "method")),
                    urlOf(request), requestHeaders, requestBody.bytes(), requestBody.skipped(),
                    status, responseHeaders, body, skipped,
                    (System.nanoTime() - startNanos) / 1_000_000L);
        } catch (Throwable t) {
            warnOnce("unable to record OkHttp exchange: " + t);
        }
    }

    private static void recordFailure(Object request, Object error, long startNanos) {
        // A failed call never produced a response; recording only successes keeps the list a
        // faithful map of calls that can be replayed as rules.
    }

    private static RequestBodyPayload requestBody(Object request) {
        try {
            Object body = reflective(request, "body");
            if (body == null) {
                return new RequestBodyPayload(null, false);
            }
            byte[] data = readBody(request);
            return new RequestBodyPayload(data, data == null);
        } catch (Throwable t) {
            return new RequestBodyPayload(null, true);
        }
    }

    private static Map<String, List<String>> mapHeaders(Object headers) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            Object multimap = reflective(headers, "toMultimap");
            if (multimap instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String name)
                            || !(entry.getValue() instanceof List<?> values)) {
                        continue;
                    }
                    List<String> strings = new ArrayList<>();
                    for (Object value : values) {
                        strings.add(String.valueOf(value));
                    }
                    result.put(name, strings);
                }
            }
        } catch (Throwable ignored) {
            // Best effort, same as request headers.
        }
        return result;
    }

    private static boolean hasHeader(Map<String, List<String>> headers, String name) {
        return headers.keySet().stream().anyMatch(key -> name.equalsIgnoreCase(key));
    }

    private static boolean isBinary(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.toLowerCase(java.util.Locale.ROOT);
        return type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/")
                || type.contains("octet-stream") || type.contains("pdf")
                || type.contains("zip") || type.contains("protobuf")
                || type.contains("multipart/form-data");
    }

    private static Object invokeQuietly(Object target, Method method, Object[] args) {
        try {
            if (!method.canAccess(target)) {
                method.setAccessible(true);
            }
            return method.invoke(target, args);
        } catch (Throwable t) {
            warnOnce("OkHttp callback failed: " + t);
            return null;
        }
    }

    private record RequestBodyPayload(byte[] bytes, boolean skipped) {
    }

    private static URI urlOf(Object request) {        try {
            Object url = reflective(request, "url");
            return (URI) reflective(url, "uri");
        } catch (Throwable t) {
            return null;
        }
    }

    private static Map<String, List<String>> headersOf(Object request) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            Object headers = reflective(request, "headers");
            Object multimap = reflective(headers, "toMultimap");
            if (multimap instanceof Map<?, ?> map) {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String name) || !(entry.getValue() instanceof List<?> values)) {
                        continue;
                    }
                    List<String> strings = new ArrayList<>();
                    for (Object value : values) {
                        strings.add(String.valueOf(value));
                    }
                    result.put(name, strings);
                }
            }
        } catch (Throwable ignored) {
            // Best effort, as with RestTemplate.
        }
        return result;
    }

    /**
     * Reads a request body via okio. Returns null when the body is one-shot (consuming it would
     * break the real request on a miss) or unreadable; body-matching rules then simply do not
     * apply and the call passes through.
     */
    private static byte[] readBody(Object request) {
        try {
            Object body = reflective(request, "body");
            if (body == null) {
                return null;
            }
            Boolean oneShot = (Boolean) invokeQuietly(body, "isOneShot");
            if (Boolean.TRUE.equals(oneShot)) {
                return null;
            }
            ClassLoader loader = body.getClass().getClassLoader();
            Class<?> bufferClass = Class.forName("okio.Buffer", true, loader);
            Object buffer = bufferClass.getConstructor().newInstance();
            Class<?> sinkClass = Class.forName("okio.BufferedSink", false, loader);
            Class<?> bodyClass = Class.forName("okhttp3.RequestBody", false, loader);
            Method writeTo = bodyClass.getMethod("writeTo", sinkClass);
            writeTo.invoke(body, buffer);
            return (byte[]) bufferClass.getMethod("readByteArray").invoke(buffer);
        } catch (Throwable t) {
            return null;
        }
    }

    static Object buildResponse(Object request, HttpForwarder.ForwardedResponse mock) throws Exception {
        ClassLoader loader = request.getClass().getClassLoader();
        Class<?> bodyClass = Class.forName("okhttp3.ResponseBody", false, loader);
        Class<?> mediaTypeClass = Class.forName("okhttp3.MediaType", false, loader);
        Class<?> headersClass = Class.forName("okhttp3.Headers", false, loader);
        Class<?> protocolClass = Class.forName("okhttp3.Protocol", false, loader);
        Class<?> builderClass = Class.forName("okhttp3.Response$Builder", false, loader);

        Object mediaType = null;
        String contentType = contentType(mock.headers());
        if (contentType != null) {
            mediaType = mediaTypeClass.getMethod("parse", String.class).invoke(null, contentType);
        }
        byte[] bodyBytes = mock.body() == null ? new byte[0] : mock.body();
        Object responseBody = bodyClass.getMethod("create", mediaTypeClass, byte[].class)
                .invoke(null, mediaType, bodyBytes);

        Object headers = headersClass.getMethod("of", String[].class)
                .invoke(null, (Object) headerArray(mock.headers()));
        Object protocol = protocolClass.getField("HTTP_1_1").get(null);

        Object builder = builderClass.getConstructor().newInstance();
        Class<?> requestClass = Class.forName("okhttp3.Request", false, loader);
        builderClass.getMethod("request", requestClass).invoke(builder, request);
        builderClass.getMethod("protocol", protocolClass).invoke(builder, protocol);
        builderClass.getMethod("code", int.class).invoke(builder, mock.status());
        builderClass.getMethod("message", String.class).invoke(builder, mock.reason());
        builderClass.getMethod("headers", headersClass).invoke(builder, headers);
        builderClass.getMethod("body", bodyClass).invoke(builder, responseBody);
        return builderClass.getMethod("build").invoke(builder);
    }

    private static String contentType(Map<String, List<String>> headers) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static String[] headerArray(Map<String, List<String>> headers) {
        List<String> flat = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            for (String value : entry.getValue()) {
                flat.add(entry.getKey());
                flat.add(value);
            }
        }
        return flat.toArray(new String[0]);
    }

    private static Class<?> callbackType(Object callback) {
        if (callback == null) {
            return Object.class;
        }
        for (Method method : callback.getClass().getMethods()) {
            if ("onResponse".equals(method.getName()) && method.getParameterCount() == 2) {
                return method.getParameterTypes()[0];
            }
        }
        return Object.class;
    }


    private static void invokeCallback(Object callback, String name, Object call, Object value) {
        try {
            for (Method method : callback.getClass().getMethods()) {
                if (name.equals(method.getName()) && method.getParameterCount() == 2) {
                    // Callbacks are commonly lambdas or package-private anonymous classes; without
                    // this the reflective call throws IllegalAccessException and the caller waits
                    // forever for a callback that was silently dropped.
                    if (!method.canAccess(callback)) {
                        method.setAccessible(true);
                    }
                    method.invoke(callback, call, value);
                    return;
                }
            }
        } catch (Throwable t) {
            // Callback errors must never escape into the business thread, but a dropped callback
            // must be visible in the log.
            warnOnce("OkHttp callback " + name + " failed: " + t);
        }
    }

    private static Object reflective(Object target, String name) throws Exception {
        Method method = target.getClass().getMethod(name);
        if (!method.canAccess(target)) {
            method.setAccessible(true);
        }
        return method.invoke(target);
    }

    private static Object invokeQuietly(Object target, String name) {
        try {
            return reflective(target, name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void warnOnce(String message) {
        com.example.mockagent.MockAgent.log("[http-intercept/okhttp] " + message);
    }
}
