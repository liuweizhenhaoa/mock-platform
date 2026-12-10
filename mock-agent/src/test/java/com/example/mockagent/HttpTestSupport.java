package com.example.mockagent;

import com.example.mockagent.http.AgentHttpRule;
import com.example.mockagent.http.HttpForwarder;
import com.example.mockagent.http.HttpRuleRegistry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Local stand-ins for the mock platform and a real downstream service.
 *
 * <p>The platform answers the agent endpoints and {@code /mock/**}; the downstream always answers
 * {@code REAL} so a test can prove a call was not rewritten. Everything runs on ephemeral loopback
 * ports, so tests never touch the developer's 8081/5173 processes.</p>
 */
public class HttpTestSupport implements AutoCloseable {

    public final HttpServer platform;
    public final HttpServer downstream;

    public volatile String httpRulesJson = "[]";
    public volatile String methodRulesJson = "[]";
    public volatile boolean mockAllowed = true;
    /** Old platforms omit the capability header entirely. */
    public volatile boolean announceAllowed = true;
    public volatile String mockReason;
    public volatile String mockResult = "HIT";
    public volatile int mockStatus = 200;
    public volatile String mockBody = "{\"mocked\":true}";
    public volatile String mockContentType = "application/json";
    /** Artificial platform latency, used to exercise cancellation and forward timeouts. */
    public volatile long mockDelayMs = 0;
    /** When true, responses use chunked transfer encoding and therefore no Content-Length. */
    public volatile boolean chunkedResponses = false;

    public final AtomicInteger mockHits = new AtomicInteger();
    public final AtomicInteger downstreamHits = new AtomicInteger();
    public final List<String> mockPaths = new CopyOnWriteArrayList<>();
    public volatile String lastMockPath;
    public volatile String lastMockQuery;
    public volatile String lastMockBody;
    public volatile Map<String, List<String>> lastMockHeaders = Map.of();
    public volatile String lastDownstreamPath;

    public HttpTestSupport() throws IOException {
        platform = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        platform.createContext("/", this::handlePlatform);
        platform.start();

        downstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        downstream.createContext("/", this::handleDownstream);
        downstream.start();
    }

    public String platformUrl() {
        return "http://127.0.0.1:" + platform.getAddress().getPort();
    }

    public String downstreamUrl() {
        return "http://127.0.0.1:" + downstream.getAddress().getPort();
    }

    /** Target host exactly as the platform would store it for the local downstream. */
    public String downstreamTargetHost() {
        return "127.0.0.1:" + downstream.getAddress().getPort();
    }

    public AgentConfig config(String environment) {
        return configWithPlatform(platformUrl(), environment);
    }

    public AgentConfig configWithPlatform(String baseUrl, String environment) {
        return config(baseUrl, environment, 4 * 1024 * 1024);
    }

    public AgentConfig config(String baseUrl, String environment, int maxResponseBytes) {
        String options = "base_url=" + baseUrl + ",project=DEMO"
                + ",httpInterceptMaxResponseBytes=" + maxResponseBytes;
        if (environment != null) {
            options += ",environment=" + environment;
        }
        return AgentConfig.parse(options, Map.of());
    }

    public AgentConfig configWithResponseLimit(String environment, int maxResponseBytes) {
        return config(platformUrl(), environment, maxResponseBytes);
    }

    /** Platform confirmation timeout, in milliseconds (clamped by AgentConfig to 100..60000). */
    public AgentConfig configWithTimeout(String environment, int timeoutMs) {
        String options = "base_url=" + platformUrl() + ",project=DEMO"
                + ",environment=" + environment
                + ",httpInterceptTimeoutMs=" + timeoutMs;
        return AgentConfig.parse(options, Map.of());
    }

    private void handlePlatform(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        if ("/api/agent/http-rules".equals(path)) {
            respond(exchange, 200, httpRulesJson, null);
            return;
        }
        if ("/api/agent/rules".equals(path)) {
            respond(exchange, 200, methodRulesJson, null);
            return;
        }
        if ("/api/agent/hits".equals(path)) {
            respond(exchange, 202, "", null);
            return;
        }
        if (path.startsWith("/mock/")) {
            mockHits.incrementAndGet();
            lastMockPath = path;
            lastMockQuery = exchange.getRequestURI().getRawQuery();
            lastMockBody = new String(body, StandardCharsets.UTF_8);
            Map<String, List<String>> headers = new LinkedHashMap<>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name, new ArrayList<>(values)));
            lastMockHeaders = headers;
            mockPaths.add(path);
            if (mockDelayMs > 0) {
                try {
                    Thread.sleep(mockDelayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (!mockAllowed) {
                respond(exchange, 403, "{\"mockAllowed\":false,\"reason\":\"PRODUCTION_ENVIRONMENT\"}",
                        "MISS");
                return;
            }
            respond(exchange, mockStatus, mockBody, mockResult);
            return;
        }
        respond(exchange, 404, "{\"matched\":false}", "MISS");
    }

    private void handleDownstream(HttpExchange exchange) throws IOException {
        downstreamHits.incrementAndGet();
        lastDownstreamPath = exchange.getRequestURI().getPath();
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().set("X-Downstream", "real");
        respond(exchange, 200, "REAL", null);
    }

    private void respond(HttpExchange exchange, int status, String body, String mockResultHeader)
            throws IOException {
        if (announceAllowed) {
            exchange.getResponseHeaders().set("X-Mock-Allowed",
                    Boolean.toString(mockAllowed));
            if (!mockAllowed && mockReason != null) {
                exchange.getResponseHeaders().set("X-Mock-Reason", mockReason);
            }
        }
        if (mockResultHeader != null) {
            exchange.getResponseHeaders().set("X-Mock-Result", mockResultHeader);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", mockContentType);
        long length = bytes.length == 0 ? -1 : (chunkedResponses ? 0 : bytes.length);
        exchange.sendResponseHeaders(status, length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    public static AgentHttpRule rule(String targetHost, String path, String method) {
        return rule(targetHost, path, method, Map.of(), Map.of(), "NONE", null);
    }

    public static AgentHttpRule rule(String targetHost, String path, String method,
                                     Map<String, String> headers, Map<String, String> query,
                                     String bodyType, String bodyValue) {
        AgentHttpRule rule = new AgentHttpRule();
        rule.setRuleId(1L);
        rule.setName("test rule");
        rule.setTargetHost(targetHost);
        rule.setPath(path);
        rule.setMethod(method);
        rule.setMatchHeaders(headers);
        rule.setMatchQuery(query);
        rule.setBodyMatchType(bodyType);
        rule.setBodyMatchValue(bodyValue);
        rule.setPriority(0);
        return rule;
    }

    @Override
    public void close() {
        platform.stop(0);
        downstream.stop(0);
        HttpRuleRegistry.clear();
        HttpForwarder.configure(null);
        MockGate.resetForTests();
    }
}
