package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * RestTemplate interception at the concrete {@code ClientHttpRequestFactory.createRequest}.
 *
 * <p>The real {@code ClientHttpRequest} is created but not executed: the callback and any
 * application interceptors write into our recording buffer, and {@code execute()} either returns
 * a synthesized {@code ClientHttpResponse} (local rule matched and the platform confirmed a hit)
 * or replays the recorded body onto the real request and executes it. Wrapping at the factory
 * (not {@code HttpAccessor}) means headers added by {@code RestTemplateBuilder.defaultHeader} or
 * {@code additionalInterceptors} are present when the request is matched. This keeps
 * RestTemplate's own error handler and response extractor in charge, so mocked 4xx/5xx responses
 * behave exactly like real ones.</p>
 *
 * <p>Reflection-only: the interceptor has no compile-time link to Spring classes, so it can be
 * woven into Spring Boot fat jars whose libraries live in a child class loader.</p>
 */
public final class RestTemplateInterceptor {

    private static final String CLIENT_HTTP_REQUEST = "org.springframework.http.client.ClientHttpRequest";
    private static final String CLIENT_HTTP_RESPONSE = "org.springframework.http.client.ClientHttpResponse";
    private static final String HTTP_HEADERS = "org.springframework.http.HttpHeaders";
    private static final String HTTP_MESSAGE = "org.springframework.http.HttpMessage";
    private static final String HTTP_OUTPUT_MESSAGE = "org.springframework.http.HttpOutputMessage";
    private static final String HTTP_REQUEST = "org.springframework.http.HttpRequest";
    private static final String HTTP_STATUS = "org.springframework.http.HttpStatus";

    private RestTemplateInterceptor() {
    }

    @RuntimeType
    public static Object createRequest(@Origin Method method,
                                       @AllArguments Object[] args,
                                       @SuperCall Callable<?> original) throws Exception {
        if ((!HttpForwarder.active()
                && !com.example.mockagent.record.RecordingRuntime.active())
                || args == null || args.length < 2
                || !(args[0] instanceof URI) || args[1] == null) {
            return original.call();
        }
        URI uri = (URI) args[0];
        String httpMethod = String.valueOf(args[1]);
        if (HttpForwarder.isPlatformUri(uri)
                || (!HttpRuleRegistry.hasTarget(httpMethod, uri)
                && !com.example.mockagent.record.RecordingRuntime.active())) {
            return original.call();
        }
        Object delegate = original.call();
        if (delegate == null) {
            return null;
        }
        try {
            ClassLoader loader = delegate.getClass().getClassLoader();
            Class<?> requestInterface = Class.forName(CLIENT_HTTP_REQUEST, false, loader);
            if (!requestInterface.isInstance(delegate)) {
                return delegate;
            }
            return Proxy.newProxyInstance(loader, new Class<?>[]{requestInterface},
                    new RecordingRequest(delegate, uri, httpMethod, loader));
        } catch (Throwable t) {
            MockAgentLogger.warnOnce("resttemplate", "unable to wrap RestTemplate request: " + t);
            return delegate;
        }
    }

    private static final class RecordingRequest implements InvocationHandler {

        private final Object delegate;
        private final URI uri;
        private final String httpMethod;
        private final ClassLoader loader;
        private ByteArrayOutputStream body;
        private boolean bodyRequested;

        private RecordingRequest(Object delegate, URI uri, String httpMethod, ClassLoader loader) {
            this.delegate = delegate;
            this.uri = uri;
            this.httpMethod = httpMethod;
            this.loader = loader;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getHeaders":
                    return headers();
                case "getBody":
                    return requestBody();
                case "getMethod":
                    return reflective(delegate, HTTP_REQUEST, "getMethod");
                case "getURI":
                    return reflective(delegate, HTTP_REQUEST, "getURI");
                case "execute":
                    return execute();
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "MockAgentRequest[" + httpMethod + " " + uri + "]";
                default:
                    return reflective(delegate, method, args);
            }
        }

        private Object headers() throws Throwable {
            return reflective(delegate, HTTP_MESSAGE, "getHeaders");
        }

        private OutputStream requestBody() {
            if (body == null) {
                body = new ByteArrayOutputStream();
                bodyRequested = true;
            }
            return body;
        }

        private Object execute() throws Throwable {
            long start = System.nanoTime();
            byte[] captured = bodyRequested ? body.toByteArray() : null;
            Map<String, List<String>> headerMap = snapshotHeaders();
            HttpForwarder.ForwardedResponse mock = HttpRuleRegistry.hasTarget(httpMethod, uri)
                    ? HttpForwarder.forward(
                    new HttpForwarder.Request(httpMethod, uri, headerMap, captured))
                    : null;
            if (mock == null) {
                if (bodyRequested) {
                    OutputStream target = (OutputStream) reflective(delegate, HTTP_OUTPUT_MESSAGE, "getBody");
                    if (target != null && captured.length > 0) {
                        target.write(captured);
                    }
                }
                Object response = reflective(delegate, CLIENT_HTTP_REQUEST, "execute");
                if (com.example.mockagent.record.RecordingRuntime.active()
                        && response != null) {
                    return captureResponse(response, start, headerMap, captured,
                            bodyRequested);
                }
                return response;
            }
            return mockResponse(mock);
        }

        private Object captureResponse(Object response, long startNanos,
                                       Map<String, List<String>> requestHeaders,
                                       byte[] requestBody, boolean bodyRequested) {
            try {
                Object headersObject = reflective(response, HTTP_MESSAGE, "getHeaders");
                Map<String, List<String>> responseHeaders = toHeaderMap(headersObject);
                String contentType = firstValue(responseHeaders, "content-type");
                int status = statusCode(response);
                byte[] prefix = null;
                InputStream remainder = null;
                boolean truncated = false;
                boolean skipped = false;
                if (isBinary(contentType)) {
                    skipped = true;
                } else {
                    InputStream input = (InputStream) reflective(response,
                            CLIENT_HTTP_RESPONSE, "getBody");
                    if (input != null) {
                        int limit = com.example.mockagent.record.RecordingRuntime.maxBodyBytes();
                        prefix = input.readNBytes(limit + 1);
                        if (prefix.length > limit) {
                            truncated = true;
                            remainder = input;
                        }
                    }
                }
                boolean requestSkipped = requestBody == null && bodyRequested;
                com.example.mockagent.record.RecordingRuntime.record(
                        httpMethod, uri, requestHeaders, requestBody, requestSkipped,
                        status, responseHeaders, prefix, skipped,
                        (System.nanoTime() - startNanos) / 1_000_000L);
                if (skipped || prefix == null) {
                    return response;
                }
                final InputStream rest = remainder;
                final byte[] buffered = prefix;
                Object wrapped = Proxy.newProxyInstance(loader,
                        new Class<?>[]{Class.forName(CLIENT_HTTP_RESPONSE, false, loader)},
                        (proxy, method, args) -> {
                            if ("getBody".equals(method.getName())) {
                                return rest == null
                                        ? new ByteArrayInputStream(buffered)
                                        : new SequenceInputStream(
                                        new ByteArrayInputStream(buffered), rest);
                            }
                            return reflective(response, method, args);
                        });
                return wrapped;
            } catch (Throwable t) {
                MockAgentLogger.warnOnce("resttemplate", "unable to record response: " + t);
                return response;
            }
        }

        private Map<String, List<String>> toHeaderMap(Object headers) {
            Map<String, List<String>> result = new LinkedHashMap<>();
            if (headers instanceof Map<?, ?> map) {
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
            return result;
        }

        private int statusCode(Object response) {
            try {
                Object raw = reflective(response, CLIENT_HTTP_RESPONSE, "getRawStatusCode");
                if (raw instanceof Number number) {
                    return number.intValue();
                }
            } catch (Throwable ignored) {
                // Spring 6 keeps getRawStatusCode as a default method; try the enum path below.
            }
            try {
                Object status = reflective(response, CLIENT_HTTP_RESPONSE, "getStatusCode");
                if (status instanceof Number number) {
                    return number.intValue();
                }
                if (status != null) {
                    Object value = status.getClass().getMethod("value").invoke(status);
                    if (value instanceof Number number) {
                        return number.intValue();
                    }
                }
            } catch (Throwable ignored) {
                // Fall through to 0: the capture still records headers and body.
            }
            return 0;
        }

        private Map<String, List<String>> snapshotHeaders() {
            Map<String, List<String>> result = new LinkedHashMap<>();
            try {
                Object headers = headers();
                if (headers instanceof Map<?, ?> map) {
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
                // Header snapshot is best effort; an empty map simply means fewer matches.
            }
            return result;
        }

        private Object mockResponse(HttpForwarder.ForwardedResponse mock) throws Exception {
            Class<?> responseInterface = Class.forName(CLIENT_HTTP_RESPONSE, false, loader);
            InvocationHandler handler = new MockResponse(mock, loader);
            return Proxy.newProxyInstance(loader, new Class<?>[]{responseInterface}, handler);
        }
    }

    private static final class MockResponse implements InvocationHandler {

        private final HttpForwarder.ForwardedResponse response;
        private final ClassLoader loader;
        private Object headers;

        private MockResponse(HttpForwarder.ForwardedResponse response, ClassLoader loader) {
            this.response = response;
            this.loader = loader;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getStatusCode":
                    return status();
                case "getRawStatusCode":
                    return response.status();
                case "getStatusText":
                    return response.reason();
                case "getBody":
                    return new ByteArrayInputStream(
                            response.body() == null ? new byte[0] : response.body());
                case "getHeaders":
                    return headers();
                case "close":
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "MockAgentResponse[" + response.status() + "]";
                default:
                    return null;
            }
        }

        private Object status() throws Exception {
            Class<?> statusClass = Class.forName(HTTP_STATUS, false, loader);
            try {
                return statusClass.getMethod("valueOf", int.class).invoke(null, response.status());
            } catch (NoSuchMethodException e) {
                // Spring 7 exposes valueOf(HttpStatusCode) only; fall back to the nearest enum.
                Object[] constants = statusClass.getEnumConstants();
                return constants == null ? null : constants[0];
            }
        }

        private Object headers() throws Exception {
            if (headers != null) {
                return headers;
            }
            Class<?> headersClass = Class.forName(HTTP_HEADERS, false, loader);
            headers = headersClass.getDeclaredConstructor().newInstance();
            Method put = headersClass.getMethod("put", String.class, List.class);
            for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
                put.invoke(headers, entry.getKey(), new ArrayList<>(entry.getValue()));
            }
            return headers;
        }
    }

    private static String firstValue(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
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

    private static Object reflective(Object target, String interfaceName, String methodName) throws Exception {
        Class<?> type = Class.forName(interfaceName, false, target.getClass().getClassLoader());
        return type.getMethod(methodName).invoke(target);
    }

    private static Object reflective(Object target, Method method, Object[] args) throws Exception {
        try {
            Method delegateMethod = target.getClass().getMethod(method.getName(), method.getParameterTypes());
            if (!delegateMethod.canAccess(target)) {
                delegateMethod.setAccessible(true);
            }
            return delegateMethod.invoke(target, args);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static final class MockAgentLogger {
        private static volatile boolean warned;

        private static void warnOnce(String client, String message) {
            if (!warned) {
                warned = true;
                com.example.mockagent.MockAgent.log("[http-intercept/" + client + "] " + message);
            }
        }
    }
}
