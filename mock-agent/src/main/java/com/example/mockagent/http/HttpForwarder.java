package com.example.mockagent.http;

import com.example.mockagent.AgentConfig;
import com.example.mockagent.MockAgent;
import com.example.mockagent.MockGate;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Forwards a locally matched outbound request to the platform's {@code /mock/{projectCode}} entry
 * and returns the platform's response. Every failure (unreachable platform, timeout, unexpected
 * status, production gate) yields {@code null}, which callers interpret as "pass through the real
 * downstream request unchanged".
 *
 * <p>Forwarding is done with an isolated JDK HTTP client: it never reuses the business client, so
 * the agent cannot recurse into its own interception, and it ignores the application's proxy
 * settings (a mock platform is usually a local/intranet address).</p>
 */
public final class HttpForwarder {

    private static final Set<String> HOP_BY_HOP = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te",
            "trailer", "transfer-encoding", "upgrade", "host", "content-length");

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private static final AtomicLong LOG_THROTTLE_AT = new AtomicLong();

    private static volatile AgentConfig config;

    /**
     * Guards against a client used by the forwarding path being intercepted recursively. The
     * forwarder itself uses the JDK HTTP client, but custom Feign/OkHttp transports are opaque to
     * us; this flag makes that safety property explicit.
     */
    private static final ThreadLocal<Boolean> FORWARDING = ThreadLocal.withInitial(() -> false);

    private HttpForwarder() {
    }

    public static void configure(AgentConfig agentConfig) {
        config = agentConfig;
    }

    /** One outbound request as seen by a client interceptor. Headers preserve multiplicity. */
    public record Request(String method, URI uri, Map<String, List<String>> headers, byte[] body) {
    }

    public record ForwardedResponse(int status, String reason, Map<String, List<String>> headers,
                                    byte[] body) {
    }

    /** Master switch plus the production gate; both must allow mocking. */
    public static boolean active() {
        AgentConfig current = config;
        return current != null && current.isHttpIntercept() && MockGate.isAllowed()
                && !isForwarding();
    }

    public static boolean isForwarding() {
        return Boolean.TRUE.equals(FORWARDING.get());
    }

    /**
     * True when {@code uri} points at the mock platform itself. Business calls to the platform
     * must never be rewritten, otherwise a rule targeting the platform origin would recurse.
     */
    public static boolean isPlatformUri(URI uri) {
        AgentConfig current = config;
        if (current == null || uri == null || current.getServer() == null) {
            return false;
        }
        try {
            URI base = URI.create(current.getServer());
            if (uri.getHost() == null || base.getHost() == null) {
                return false;
            }
            if (!uri.getHost().equalsIgnoreCase(base.getHost())) {
                return false;
            }
            String scheme = base.getScheme() == null ? "http" : base.getScheme();
            if (!scheme.equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            return effectivePort(base) == effectivePort(uri);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    public static boolean needsBody(String method, URI uri, Map<String, List<String>> headers) {
        return active() && HttpRuleRegistry.needsBody(method, uri, headers);
    }

    /**
     * Returns the platform's response when a rule matched, or {@code null} when the caller must
     * execute the original request. Never throws.
     */
    public static ForwardedResponse forward(Request request) {
        if (!active() || request == null || request.uri() == null
                || isPlatformUri(request.uri())) {
            return null;
        }
        AgentConfig current = config;
        try {
            if (HttpRuleRegistry.match(request.method(), request.uri(), request.headers(),
                    request.body()) == null) {
                return null;
            }
            HttpRequest platformRequest = buildRequest(current, request);
            HttpResponse<InputStream> response;
            FORWARDING.set(true);
            try {
                // Stream rather than ofByteArray: a mocked response can be arbitrarily large and
                // must not be buffered before we know its size.
                response = CLIENT.send(platformRequest,
                        HttpResponse.BodyHandlers.ofInputStream());
            } finally {
                FORWARDING.set(false);
            }
            try (InputStream in = response.body()) {
                String marker = firstHeader(response, "X-Mock-Result");
                if (!"HIT".equalsIgnoreCase(marker)) {
                    // No rule matched on the platform (or the platform blocked the call). The
                    // agent's local match was a stale superset; behaving as a miss keeps the app
                    // correct.
                    if (marker != null || response.statusCode() != 404) {
                        logThrottled("platform did not confirm a mock hit ("
                                + response.statusCode() + "), passing through");
                    }
                    return null;
                }
                String contentType = firstHeader(response, "Content-Type");
                if (isStreaming(contentType)) {
                    logThrottled("platform returned a streaming response, passing through");
                    return null;
                }
                long declared = contentLength(response);
                if (declared > current.getHttpInterceptMaxResponseBytes()) {
                    logThrottled("platform response is " + declared
                            + " bytes, above the " + current.getHttpInterceptMaxResponseBytes()
                            + "-byte cap; passing through");
                    return null;
                }
                byte[] body = readCapped(in, current.getHttpInterceptMaxResponseBytes());
                if (body == null) {
                    logThrottled("platform response exceeded the "
                            + current.getHttpInterceptMaxResponseBytes()
                            + "-byte cap; passing through");
                    return null;
                }
                Map<String, List<String>> headers = new LinkedHashMap<>();
                response.headers().map().forEach((name, values) -> {
                    if (!isHopByHop(name)) {
                        headers.put(name, new ArrayList<>(values));
                    }
                });
                return new ForwardedResponse(response.statusCode(),
                        reasonPhrase(response.statusCode()), headers, body);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            logThrottled("unable to reach mock platform, passing through: " + e.getMessage());
            return null;
        }
    }

    private static boolean isStreaming(String contentType) {
        if (contentType == null) {
            return false;
        }
        String normalized = contentType.toLowerCase(Locale.ROOT).trim();
        return normalized.startsWith("text/event-stream")
                || normalized.startsWith("application/stream+json")
                || normalized.startsWith("application/x-ndjson");
    }

    private static long contentLength(HttpResponse<?> response) {
        String value = firstHeader(response, "Content-Length");
        if (value == null) {
            return -1L;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** Reads at most {@code max} bytes; returns null as soon as the limit is exceeded. */
    private static byte[] readCapped(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(max, 8192));
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (read == 0) {
                continue;
            }
            total += read;
            if (total > max) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static HttpRequest buildRequest(AgentConfig current, Request request) {
        URI target = platformUri(current, request.uri());
        HttpRequest.Builder builder = HttpRequest.newBuilder(target)
                .timeout(Duration.ofMillis(current.getHttpInterceptTimeoutMs()));
        for (Map.Entry<String, List<String>> entry : request.headers().entrySet()) {
            if (entry.getKey() == null || isHopByHop(entry.getKey())) {
                continue;
            }
            for (String value : entry.getValue()) {
                if (value != null) {
                    builder.header(entry.getKey(), value);
                }
            }
        }
        if (current.getEnvironment() != null && !current.getEnvironment().isBlank()) {
            builder.header("X-Mock-Env", current.getEnvironment().trim());
        }
        String method = request.method() == null ? "GET" : request.method().toUpperCase(Locale.ROOT);
        byte[] body = request.body();
        if ("GET".equals(method) || "HEAD".equals(method) || "DELETE".equals(method)
                || body == null || body.length == 0) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        }
        return builder.build();
    }

    /** Builds {@code base/mock/{projectCode}{path}?{query}} keeping the original encoding. */
    static URI platformUri(AgentConfig current, URI original) {
        String base = current.getServer();
        String project = URLEncoder.encode(current.getProjectCode(), StandardCharsets.UTF_8)
                .replace("+", "%20");
        String path = original.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        StringBuilder url = new StringBuilder(base)
                .append("/mock/").append(project).append(path);
        if (original.getRawQuery() != null && !original.getRawQuery().isEmpty()) {
            url.append('?').append(original.getRawQuery());
        }
        return URI.create(url.toString());
    }

    private static String firstHeader(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }

    private static boolean isHopByHop(String name) {
        return name != null && HOP_BY_HOP.contains(name.toLowerCase(Locale.ROOT));
    }

    private static String reasonPhrase(int status) {
        return switch (status) {
            case 200 -> "OK";
            case 201 -> "Created";
            case 202 -> "Accepted";
            case 204 -> "No Content";
            case 301 -> "Moved Permanently";
            case 302 -> "Found";
            case 304 -> "Not Modified";
            case 400 -> "Bad Request";
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            case 404 -> "Not Found";
            case 405 -> "Method Not Allowed";
            case 409 -> "Conflict";
            case 422 -> "Unprocessable Entity";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "Mocked";
        };
    }

    /** Keeps a hot failing path from flooding stderr: at most one line every 30 seconds. */
    private static void logThrottled(String message) {
        long now = System.currentTimeMillis();
        long previous = LOG_THROTTLE_AT.get();
        if (now - previous < 30_000L) {
            return;
        }
        if (LOG_THROTTLE_AT.compareAndSet(previous, now)) {
            MockAgent.log(message);
        }
    }
}
