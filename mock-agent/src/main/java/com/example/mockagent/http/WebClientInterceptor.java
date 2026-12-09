package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;
import net.bytebuddy.implementation.bind.annotation.This;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Spring WebClient interception at the concrete {@code ExchangeFunction.exchange(ClientRequest)}.
 *
 * <p>This is the latest point where WebClient still exposes the immutable request (method, URI,
 * headers and body inserter) and before the connector opens a socket. A local rule hit is turned
 * into a {@code ClientResponse} without subscribing to the real exchange. A miss delegates to the
 * original exchange untouched. Forwarding is blocking by design, so it is moved to Reactor's
 * bounded-elastic scheduler instead of the caller's (usually Netty) event loop.</p>
 *
 * <p>Everything is reflection-only: the agent must load in applications that do not have WebFlux
 * and must work with the Spring 5.3 and 6.x class loaders. Body rules are matched by replaying
 * the request's body inserter into a recording {@code ClientHttpRequest} on a worker thread; the
 * real request is still written by WebClient when the exchange is delegated.</p>
 */
public final class WebClientInterceptor {

    private static final String CLIENT_REQUEST =
            "org.springframework.web.reactive.function.client.ClientRequest";
    private static final String CLIENT_RESPONSE =
            "org.springframework.web.reactive.function.client.ClientResponse";
    private static final String CLIENT_RESPONSE_BUILDER =
            "org.springframework.web.reactive.function.client.ClientResponse$Builder";
    private static final String CLIENT_HTTP_REQUEST =
            "org.springframework.http.client.reactive.ClientHttpRequest";
    private static final String HTTP_HEADERS = "org.springframework.http.HttpHeaders";
    private static final String HTTP_STATUS = "org.springframework.http.HttpStatus";
    private static final String MONO = "reactor.core.publisher.Mono";
    private static final String FLUX = "reactor.core.publisher.Flux";
    private static final String SCHEDULER = "reactor.core.scheduler.Scheduler";
    private static final String SCHEDULERS = "reactor.core.scheduler.Schedulers";
    private static final String DATA_BUFFER_FACTORY =
            "org.springframework.core.io.buffer.DefaultDataBufferFactory";
    private static final String DATA_BUFFER_UTILS =
            "org.springframework.core.io.buffer.DataBufferUtils";

    private WebClientInterceptor() {
    }

    @RuntimeType
    public static Object exchange(@This Object target,
                                  @AllArguments Object[] args,
                                  @SuperCall Callable<?> original) throws Exception {
        if (!HttpForwarder.active() || args == null || args.length != 1 || args[0] == null) {
            return original.call();
        }
        Object clientRequest = args[0];
        ClassLoader loader = clientRequest.getClass().getClassLoader();
        String method;
        URI uri;
        Map<String, List<String>> headers;
        try {
            method = String.valueOf(invoke(clientRequest, "method"));
            uri = (URI) invoke(clientRequest, "url");
            headers = headersOf(invoke(clientRequest, "headers"));
        } catch (Throwable t) {
            MockAgentLogger.warnOnce("webclient", "unable to read WebClient request: " + t);
            return original.call();
        }
        if (uri == null || HttpForwarder.isPlatformUri(uri)
                || !HttpRuleRegistry.hasTarget(method, uri)) {
            return original.call();
        }
        Object originalMono = original.call();
        if (originalMono == null) {
            return null;
        }
        boolean needsBody = HttpRuleRegistry.needsBody(method, uri, headers);
        return async(loader, method, uri, headers,
                needsBody ? clientRequest : null, target, originalMono);
    }

    /**
     * Returns a Mono that captures the body (when needed), performs the blocking platform
     * confirmation on the bounded-elastic scheduler, and either emits our response or resubscribes
     * to the untouched original exchange.
     */
    private static Object async(ClassLoader loader, String method, URI uri,
                                Map<String, List<String>> headers, Object clientRequest,
                                Object target, Object originalMono) throws Exception {
        Class<?> monoClass = Class.forName(MONO, false, loader);
        Class<?> schedulerClass = Class.forName(SCHEDULER, false, loader);
        Class<?> schedulersClass = Class.forName(SCHEDULERS, false, loader);
        Object boundedElastic = schedulersClass.getMethod("boundedElastic").invoke(null);
        Method just = monoClass.getMethod("just", Object.class);
        Method flatMap = monoClass.getMethod("flatMap", java.util.function.Function.class);
        Method subscribeOn = monoClass.getMethod("subscribeOn", schedulerClass);

        Object deferred = monoClass.getMethod("fromCallable", Callable.class)
                .invoke(null, (Callable<Object>) () -> {
                    Capture capture = new Capture();
                    if (clientRequest != null
                            && !captureBody(loader, clientRequest, target, headers, capture)) {
                        return originalMono;
                    }
                    HttpForwarder.ForwardedResponse mock = HttpForwarder.forward(
                            new HttpForwarder.Request(method, uri, headers, capture.body));
                    if (mock == null) {
                        return originalMono;
                    }
                    return just.invoke(null, clientResponse(loader, mock));
                });
        Object scheduled = subscribeOn.invoke(deferred, boundedElastic);
        return flatMap.invoke(scheduled,
                (java.util.function.Function<Object, Object>) value -> value);
    }

    /**
     * Replays the body inserter into a proxy request. The proxy is only used for matching; the
     * original exchange remains responsible for the real request. Returns false when the body
     * cannot be captured safely, in which case the caller must pass through instead of matching
     * a potentially different request.
     */
    private static boolean captureBody(ClassLoader loader, Object clientRequest, Object target,
                                       Map<String, List<String>> headers, Capture capture) {
        try {
            Class<?> requestType = Class.forName(CLIENT_HTTP_REQUEST, false, loader);
            Object recording = Proxy.newProxyInstance(loader, new Class<?>[]{requestType},
                    new RecordingRequest(loader, (String) invoke(clientRequest, "logPrefix"),
                            (URI) invoke(clientRequest, "url"),
                            invoke(clientRequest, "method"), capture));
            Object strategies = field(target, "strategies");
            Class<?> strategiesType = Class.forName(
                    "org.springframework.web.reactive.function.client.ExchangeStrategies",
                    false, loader);
            if (strategies == null) {
                strategies = strategiesType.getMethod("withDefaults").invoke(null);
            }
            Class<?> clientRequestType = Class.forName(CLIENT_REQUEST, false, loader);
            Object write = clientRequestType.getMethod("writeTo", requestType, strategiesType)
                    .invoke(clientRequest, recording, strategies);
            Class.forName(MONO, false, loader).getMethod("block").invoke(write);
            Map<String, List<String>> snapshot = headersOf(invoke(recording, "getHeaders"));
            headers.clear();
            headers.putAll(snapshot);
            return true;
        } catch (Throwable t) {
            // A body that cannot be replayed is not safe to match: let the real call proceed.
            Throwable cause = t;
            while ((cause instanceof java.lang.reflect.InvocationTargetException
                    || cause instanceof java.lang.reflect.UndeclaredThrowableException)
                    && cause.getCause() != null) {
                cause = cause.getCause();
            }
            MockAgentLogger.warnOnce("webclient",
                    "unable to capture WebClient body: " + cause);
            return false;
        }
    }

    private static Object clientResponse(ClassLoader loader,
                                         HttpForwarder.ForwardedResponse response) throws Exception {
        Class<?> responseType = Class.forName(CLIENT_RESPONSE, false, loader);
        Class<?> builderType = Class.forName(CLIENT_RESPONSE_BUILDER, false, loader);
        Class<?> statusType = Class.forName(HTTP_STATUS, false, loader);
        Object status = statusType.getMethod("valueOf", int.class).invoke(null, response.status());
        Object builder = null;
        for (Method candidate : responseType.getMethods()) {
            if (!candidate.getName().equals("create") || candidate.getParameterCount() != 1) {
                continue;
            }
            if (candidate.getParameterTypes()[0].isInstance(status)) {
                builder = candidate.invoke(null, status);
                break;
            }
        }
        if (builder == null) {
            throw new IllegalStateException("ClientResponse.create(HttpStatus) is unavailable");
        }
        Method header = builderType.getMethod("header", String.class, String[].class);
        for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
            header.invoke(builder, entry.getKey(), entry.getValue().toArray(String[]::new));
        }
        if (response.body() != null && response.body().length > 0) {
            Class<?> factoryType = Class.forName(DATA_BUFFER_FACTORY, false, loader);
            Object factory = factoryType.getField("sharedInstance").get(null);
            Object buffer = factoryType.getMethod("wrap", byte[].class)
                    .invoke(factory, (Object) response.body());
            Class<?> fluxType = Class.forName(FLUX, false, loader);
            Object body = fluxType.getMethod("just", Object[].class)
                    .invoke(null, (Object) new Object[]{buffer});
            builderType.getMethod("body", fluxType).invoke(builder, body);
        }
        return builderType.getMethod("build").invoke(builder);
    }

    private static Map<String, List<String>> headersOf(Object headers) {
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

    private static Object field(Object target, String name) {
        if (target == null) {
            return null;
        }
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                if (!field.canAccess(target)) {
                    field.setAccessible(true);
                }
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                // Try the superclass; Spring sometimes moves fields into a base type.
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Object invoke(Object target, String name) throws Exception {
        Method method = target.getClass().getMethod(name);
        if (!method.canAccess(target)) {
            method.setAccessible(true);
        }
        return method.invoke(target);
    }

    /** Per-request capture target; kept local so concurrent WebClient calls cannot mix bodies. */
    private static final class Capture {
        private byte[] body;
    }

    private static final class RecordingRequest implements InvocationHandler {

        private final ClassLoader loader;
        private final String logPrefix;
        private final URI uri;
        private final Object method;
        private final Object headers;
        private final Object cookies;
        private final Capture capture;

        private RecordingRequest(ClassLoader loader, String logPrefix, URI uri, Object method,
                                 Capture capture) {
            this.loader = loader;
            this.logPrefix = logPrefix;
            this.uri = uri;
            this.method = method;
            this.capture = capture;
            this.headers = newInstance(HTTP_HEADERS);
            this.cookies = newInstance("org.springframework.util.LinkedMultiValueMap");
        }

        @Override
        public Object invoke(Object proxy, Method called, Object[] args) throws Throwable {
            switch (called.getName()) {
                case "getHeaders":
                    return headers;
                case "getCookies":
                    return cookies;
                case "getMethod":
                    return method;
                case "getURI":
                    return uri;
                case "getNativeRequest":
                    return null;
                case "bufferFactory":
                    Class<?> factory = Class.forName(DATA_BUFFER_FACTORY, false, loader);
                    return factory.getField("sharedInstance").get(null);
                case "writeWith":
                    return writeBody(args == null || args.length == 0 ? null : args[0]);
                case "setComplete":
                    return emptyMono();
                case "isCommitted":
                    return false;
                case "beforeCommit":
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "toString":
                    return "MockAgentWebClientRequest[" + logPrefix + "]";
                default:
                    return null;
            }
        }

        private Object writeBody(Object publisher) throws Exception {
            Class<?> utils = Class.forName(DATA_BUFFER_UTILS, false, loader);
            Object joined = utils.getMethod("join", Class.forName(
                            "org.reactivestreams.Publisher", false, loader))
                    .invoke(null, publisher);
            Object buffer = Class.forName(MONO, false, loader)
                    .getMethod("block").invoke(joined);
            if (buffer == null) {
                capture.body = new byte[0];
                return emptyMono();
            }
            try {
                // asByteBuffer() exists on DataBuffer in both Spring 5.3 and 6.x; toByteBuffer()
                // is newer and absent from the 5.3 DefaultDataBuffer implementation.
                ByteBuffer byteBuffer = (ByteBuffer) buffer.getClass()
                        .getMethod("asByteBuffer").invoke(buffer);
                byte[] bytes = new byte[byteBuffer.remaining()];
                byteBuffer.get(bytes);
                capture.body = bytes;
            } finally {
                utils.getMethod("release", Class.forName(
                                "org.springframework.core.io.buffer.DataBuffer", false, loader))
                        .invoke(null, buffer);
            }
            return emptyMono();
        }

        private Object emptyMono() throws Exception {
            return Class.forName(MONO, false, loader).getMethod("empty").invoke(null);
        }

        private Object newInstance(String className) {
            try {
                return Class.forName(className, false, loader)
                        .getDeclaredConstructor().newInstance();
            } catch (Throwable t) {
                return null;
            }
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
