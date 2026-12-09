package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import java.lang.reflect.Constructor;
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
 * Apache HttpClient 5.x interception at {@code InternalHttpClient/MinimalHttpClient.doExecute}.
 *
 * <p>Returns a real {@code CloseableHttpResponse} built around a {@code BasicClassicHttpResponse}
 * (the class is final, so a proxy is impossible). Reflection keeps the interceptor free of
 * compile-time links to hc5, which matters in Spring Boot fat jars.</p>
 */
public final class Apache5Interceptor {

    private Apache5Interceptor() {
    }

    @RuntimeType
    public static Object doExecute(@Origin Method method,
                                   @AllArguments Object[] args,
                                   @SuperCall Callable<?> original) throws Exception {
        if (!HttpForwarder.active() || args == null || args.length < 3 || args[1] == null) {
            return original.call();
        }
        Object target = args[0];
        Object request = args[1];
        Object entity = null;
        byte[] body = null;
        String contentType = null;
        try {
            URI uri = effectiveUri(target, request);
            if (uri == null || HttpForwarder.isPlatformUri(uri)) {
                return original.call();
            }
            String httpMethod = String.valueOf(reflective(request, "getMethod"));
            Map<String, List<String>> headers = headersOf(request);
            if (!HttpRuleRegistry.hasTarget(httpMethod, uri)) {
                return original.call();
            }
            if (HttpForwarder.needsBody(httpMethod, uri, headers)) {
                entity = invokeQuietly(request, "getEntity");
                if (entity != null) {
                    contentType = (String) invokeQuietly(entity, "getContentType");
                    body = readEntity(entity);
                }
            }
            HttpForwarder.ForwardedResponse mock = HttpForwarder.forward(
                    new HttpForwarder.Request(httpMethod, uri, headers, body));
            if (mock == null) {
                if (entity != null && body != null) {
                    restoreEntity(request, body, contentType);
                }
                return original.call();
            }
            return mockResponse(mock, request.getClass().getClassLoader());
        } catch (Throwable t) {
            if (entity != null && body != null) {
                restoreEntity(request, body, contentType);
            }
            com.example.mockagent.MockAgent.log(
                    "[http-intercept/apache5] match failed, passing through: " + t);
            return original.call();
        }
    }

    private static URI effectiveUri(Object target, Object request) {
        try {
            Object uri = reflective(request, "getUri");
            if (uri instanceof URI parsed && parsed.isAbsolute()) {
                return parsed;
            }
            String raw = String.valueOf(reflective(request, "getRequestUri"));
            if (raw.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
                return URI.create(raw);
            }
            if (target == null) {
                return null;
            }
            String scheme = String.valueOf(reflective(target, "getSchemeName"));
            String host = authorityHost(String.valueOf(reflective(target, "getHostName")));
            int port = (Integer) reflective(target, "getPort");
            StringBuilder url = new StringBuilder(scheme).append("://").append(host);
            if (port > 0) {
                url.append(':').append(port);
            }
            if (!raw.startsWith("/")) {
                url.append('/');
            }
            url.append(raw);
            return URI.create(url.toString());
        } catch (Throwable t) {
            return null;
        }
    }

    private static Map<String, List<String>> headersOf(Object request) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            Object headers = reflective(request, "getHeaders");
            if (headers instanceof Object[] array) {
                for (Object header : array) {
                    String name = String.valueOf(reflective(header, "getName"));
                    String value = String.valueOf(reflective(header, "getValue"));
                    result.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
                }
            }
        } catch (Exception ignored) {
            // Best effort.
        }
        return result;
    }

    private static byte[] readEntity(Object entity) {
        try {
            ClassLoader loader = entity.getClass().getClassLoader();
            Class<?> entityUtils = Class.forName("org.apache.hc.core5.http.io.entity.EntityUtils",
                    false, loader);
            Class<?> entityClass = Class.forName("org.apache.hc.core5.http.HttpEntity", false, loader);
            return (byte[]) entityUtils.getMethod("toByteArray", entityClass).invoke(null, entity);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void restoreEntity(Object request, byte[] body, String contentType) {
        try {
            ClassLoader loader = request.getClass().getClassLoader();
            Object restored = newEntity(loader, body, contentType);
            Class<?> entityClass = Class.forName("org.apache.hc.core5.http.HttpEntity", false, loader);
            Class<?> container = Class.forName("org.apache.hc.core5.http.HttpEntityContainer",
                    false, loader);
            container.getMethod("setEntity", entityClass).invoke(request, restored);
        } catch (Throwable t) {
            com.example.mockagent.MockAgent.log(
                    "[http-intercept/apache5] unable to restore request entity: " + t);
        }
    }

    private static Object newEntity(ClassLoader loader, byte[] body, String contentType)
            throws Exception {
        Class<?> byteArrayEntity = Class.forName(
                "org.apache.hc.core5.http.io.entity.ByteArrayEntity", false, loader);
        Class<?> contentTypeClass = Class.forName("org.apache.hc.core5.http.ContentType",
                false, loader);
        Object parsed = contentType == null ? null
                : contentTypeClass.getMethod("parse", CharSequence.class).invoke(null, contentType);
        return byteArrayEntity.getConstructor(byte[].class, contentTypeClass)
                .newInstance(body == null ? new byte[0] : body, parsed);
    }

    private static Object mockResponse(HttpForwarder.ForwardedResponse mock, ClassLoader loader)
            throws Exception {
        Class<?> basicClass = Class.forName("org.apache.hc.core5.http.message.BasicClassicHttpResponse",
                false, loader);
        Object basic = basicClass.getConstructor(int.class, String.class)
                .newInstance(mock.status(), mock.reason());

        Class<?> headerClass = Class.forName("org.apache.hc.core5.http.Header", false, loader);
        Class<?> basicHeader = Class.forName("org.apache.hc.core5.http.message.BasicHeader",
                false, loader);
        Method addHeader = basicClass.getMethod("addHeader", headerClass);
        for (Map.Entry<String, List<String>> entry : mock.headers().entrySet()) {
            for (String value : entry.getValue()) {
                addHeader.invoke(basic, basicHeader.getConstructor(String.class, Object.class)
                        .newInstance(entry.getKey(), value));
            }
        }
        Class<?> entityClass = Class.forName("org.apache.hc.core5.http.HttpEntity", false, loader);
        basicClass.getMethod("setEntity", entityClass)
                .invoke(basic, newEntity(loader, mock.body(), contentType(mock)));

        Class<?> closeable = Class.forName(
                "org.apache.hc.client5.http.impl.classic.CloseableHttpResponse", false, loader);
        Class<?> classicResponse = Class.forName("org.apache.hc.core5.http.ClassicHttpResponse",
                false, loader);
        Class<?> execRuntime = Class.forName("org.apache.hc.client5.http.classic.ExecRuntime",
                false, loader);
        Constructor<?> constructor = closeable.getDeclaredConstructor(classicResponse, execRuntime);
        constructor.setAccessible(true);
        return constructor.newInstance(basic, null);
    }

    private static String contentType(HttpForwarder.ForwardedResponse response) {
        for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static String authorityHost(String host) {
        if (host == null || host.isEmpty()) {
            return host;
        }
        if (host.contains(":") && !host.startsWith("[")) {
            return "[" + host + "]";
        }
        return host;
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
}
