package com.example.mockagent.http;

import net.bytebuddy.implementation.bind.annotation.AllArguments;
import net.bytebuddy.implementation.bind.annotation.Origin;
import net.bytebuddy.implementation.bind.annotation.RuntimeType;
import net.bytebuddy.implementation.bind.annotation.SuperCall;

import java.io.ByteArrayInputStream;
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
 * Apache HttpClient 4.x interception at {@code InternalHttpClient/MinimalHttpClient.doExecute}.
 *
 * <p>Matches before the connection is opened. On a hit the method returns a synthesized
 * {@code CloseableHttpResponse}; on a miss any consumed request entity is restored from a byte
 * copy and the original execution proceeds.</p>
 */
public final class Apache4Interceptor {

    private static final String ENTITY_ENCLOSING = "org.apache.http.HttpEntityEnclosingRequest";

    private Apache4Interceptor() {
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
        try {
            URI uri = effectiveUri(target, request);
            if (uri == null || HttpForwarder.isPlatformUri(uri)) {
                return original.call();
            }
            Object requestLine = reflective(request, "getRequestLine");
            Class<?> requestLineInterface = Class.forName("org.apache.http.RequestLine",
                    false, request.getClass().getClassLoader());
            String httpMethod = String.valueOf(
                    requestLineInterface.getMethod("getMethod").invoke(requestLine));
            Map<String, List<String>> headers = headersOf(request);
            if (!HttpRuleRegistry.hasTarget(httpMethod, uri)) {
                return original.call();
            }

            byte[] body = null;
            Object entity = null;
            String contentType = null;
            boolean needsBody = HttpForwarder.needsBody(httpMethod, uri, headers);
            if (needsBody && isInstance(request, ENTITY_ENCLOSING)) {
                entity = reflective(request, "getEntity");
                if (entity != null) {
                    contentType = entityContentType(entity);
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
            return mockResponse(method.getReturnType(), mock, request.getClass().getClassLoader());
        } catch (Throwable t) {
            com.example.mockagent.MockAgent.log("[http-intercept/apache4] match failed, passing through: " + t);
            return original.call();
        }
    }

    private static URI effectiveUri(Object target, Object request) throws Exception {
        Object requestLine = reflective(request, "getRequestLine");
        String rawUri = String.valueOf(requestLine.getClass().getMethod("getUri").invoke(requestLine));
        if (rawUri.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            return URI.create(rawUri);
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
        if (!rawUri.startsWith("/")) {
            url.append('/');
        }
        url.append(rawUri);
        return URI.create(url.toString());
    }

    private static Map<String, List<String>> headersOf(Object request) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try {
            Object headers = reflective(request, "getAllHeaders");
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

    private static String entityContentType(Object entity) {
        try {
            Object contentType = reflective(entity, "getContentType");
            return contentType == null ? null
                    : String.valueOf(contentType.getClass().getMethod("getValue").invoke(contentType));
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readEntity(Object entity) {
        try {
            Class<?> entityUtils = Class.forName("org.apache.http.util.EntityUtils",
                    false, entity.getClass().getClassLoader());
            return (byte[]) entityUtils.getMethod("toByteArray",
                    Class.forName("org.apache.http.HttpEntity", false,
                            entity.getClass().getClassLoader())).invoke(null, entity);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void restoreEntity(Object request, byte[] body, String contentType) {
        try {
            ClassLoader loader = request.getClass().getClassLoader();
            Class<?> entityClass = Class.forName("org.apache.http.HttpEntity", false, loader);
            Class<?> byteArrayEntity = Class.forName("org.apache.http.entity.ByteArrayEntity",
                    false, loader);
            Object restored;
            if (contentType != null) {
                Class<?> contentTypeClass = Class.forName("org.apache.http.entity.ContentType",
                        false, loader);
                Object parsed = contentTypeClass.getMethod("parse", String.class)
                        .invoke(null, contentType);
                restored = byteArrayEntity.getConstructor(byte[].class, contentTypeClass)
                        .newInstance(body, parsed);
            } else {
                restored = byteArrayEntity.getConstructor(byte[].class).newInstance((Object) body);
            }
            Class<?> enclosing = Class.forName(ENTITY_ENCLOSING, false, loader);
            enclosing.getMethod("setEntity", entityClass).invoke(request, restored);
        } catch (Throwable t) {
            // Restoring the entity failed: the caller's body may be lost. Keep the log loud once.
            com.example.mockagent.MockAgent.log("[http-intercept/apache4] unable to restore request entity: " + t);
        }
    }

    private static Object mockResponse(Class<?> responseInterface,
                                       HttpForwarder.ForwardedResponse mock,
                                       ClassLoader loader) {
        InvocationHandler handler = new MockResponse(mock, loader);
        return Proxy.newProxyInstance(loader, new Class<?>[]{responseInterface}, handler);
    }

    private static final class MockResponse implements InvocationHandler {

        private final HttpForwarder.ForwardedResponse response;
        private final ClassLoader loader;
        private Object statusLine;
        private Object entity;
        private Object[] headers;

        private MockResponse(HttpForwarder.ForwardedResponse response, ClassLoader loader) {
            this.response = response;
            this.loader = loader;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getStatusLine":
                    return statusLine();
                case "setStatusLine":
                    return null;
                case "getCode":
                    return response.status();
                case "getEntity":
                    return entity();
                case "setEntity":
                    entity = args == null ? null : args[0];
                    return null;
                case "getHeaders":
                case "getAllHeaders":
                    return allHeaders();
                case "getFirstHeader":
                case "getLastHeader":
                    return firstHeader(args == null || args.length == 0 ? null : String.valueOf(args[0]));
                case "containsHeader":
                    return firstHeader(args == null || args.length == 0 ? null : String.valueOf(args[0])) != null;
                case "getProtocolVersion":
                    return httpVersion();
                case "getLocale":
                    return null;
                case "setLocale":
                case "addHeader":
                case "setHeader":
                case "removeHeader":
                case "removeHeaders":
                    return null;
                case "close":
                    return null;
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                case "toString":
                    return "MockAgentHttpResponse[" + response.status() + "]";
                default:
                    return null;
            }
        }

        private Object statusLine() throws Exception {
            if (statusLine != null) {
                return statusLine;
            }
            Class<?> statusLineClass = Class.forName("org.apache.http.StatusLine", false, loader);
            statusLine = Proxy.newProxyInstance(loader, new Class<?>[]{statusLineClass},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getStatusCode" -> response.status();
                        case "getReasonPhrase" -> response.reason();
                        case "getProtocolVersion" -> httpVersion();
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == (args == null ? null : args[0]);
                        case "toString" -> response.status() + " " + response.reason();
                        default -> null;
                    });
            return statusLine;
        }

        private Object httpVersion() throws Exception {
            Class<?> versionClass = Class.forName("org.apache.http.HttpVersion", false, loader);
            return versionClass.getField("HTTP_1_1").get(null);
        }

        private Object entity() throws Exception {
            if (entity != null) {
                return entity;
            }
            Class<?> entityClass = Class.forName("org.apache.http.HttpEntity", false, loader);
            Class<?> byteArrayEntity = Class.forName("org.apache.http.entity.ByteArrayEntity",
                    false, loader);
            byte[] bytes = response.body() == null ? new byte[0] : response.body();
            if (contentType() != null) {
                Class<?> contentTypeClass = Class.forName("org.apache.http.entity.ContentType",
                        false, loader);
                Object parsed = contentTypeClass.getMethod("parse", String.class)
                        .invoke(null, contentType());
                entity = byteArrayEntity.getConstructor(byte[].class, contentTypeClass)
                        .newInstance(bytes, parsed);
            } else {
                entity = byteArrayEntity.getConstructor(byte[].class).newInstance((Object) bytes);
            }
            return entity;
        }

        private String contentType() {
            for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
                if ("content-type".equalsIgnoreCase(entry.getKey()) && !entry.getValue().isEmpty()) {
                    return entry.getValue().get(0);
                }
            }
            return null;
        }

        private Object[] allHeaders() throws Exception {
            if (headers != null) {
                return headers;
            }
            Class<?> headerClass = Class.forName("org.apache.http.Header", false, loader);
            Class<?> basicHeader = Class.forName("org.apache.http.message.BasicHeader",
                    false, loader);
            List<Object> list = new ArrayList<>();
            for (Map.Entry<String, List<String>> entry : response.headers().entrySet()) {
                for (String value : entry.getValue()) {
                    list.add(basicHeader.getConstructor(String.class, String.class)
                            .newInstance(entry.getKey(), value));
                }
            }
            Object typed = java.lang.reflect.Array.newInstance(headerClass, list.size());
            for (int i = 0; i < list.size(); i++) {
                java.lang.reflect.Array.set(typed, i, list.get(i));
            }
            headers = (Object[]) typed;
            return headers;
        }

        private Object firstHeader(String name) throws Exception {
            if (name == null) {
                return null;
            }
            for (Object header : allHeaders()) {
                if (name.equalsIgnoreCase(String.valueOf(reflective(header, "getName")))) {
                    return header;
                }
            }
            return null;
        }
    }

    private static boolean isInstance(Object value, String interfaceName) {
        for (Class<?> type = value.getClass(); type != null; type = type.getSuperclass()) {
            for (Class<?> iface : type.getInterfaces()) {
                if (iface.getName().equals(interfaceName) || isInstance(iface, interfaceName)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isInstance(Class<?> type, String interfaceName) {
        if (type.getName().equals(interfaceName)) {
            return true;
        }
        for (Class<?> iface : type.getInterfaces()) {
            if (isInstance(iface, interfaceName)) {
                return true;
            }
        }
        return false;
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
}
