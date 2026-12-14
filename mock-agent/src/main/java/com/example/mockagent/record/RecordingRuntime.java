package com.example.mockagent.record;

import com.example.mockagent.AgentConfig;
import com.example.mockagent.MockAgent;
import com.example.mockagent.MockGate;
import com.example.mockagent.http.HttpForwarder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Probe-side recorder. Capture is opt-in: {@code recordEnabled=false} is the default and makes
 * {@link #active()} a single volatile read, so every interceptor keeps its previous zero-cost
 * pass-through. The platform can pause/resume capture through the heartbeat response, but it can
 * never enable a probe whose local {@code recordEnabled} is off.
 */
public final class RecordingRuntime {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .proxy(HttpClient.Builder.NO_PROXY)
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final Object QUEUE_LOCK = new Object();
    private static final ArrayDeque<RecordedExchange> QUEUE = new ArrayDeque<>();
    private static final AtomicLong DROPPED = new AtomicLong();
    private static final AtomicLong UPLOAD_FAILURES = new AtomicLong();

    private static final Set<String> BINARY_TYPES = Set.of(
            "application/octet-stream", "application/pdf", "application/zip",
            "application/gzip", "application/x-gzip", "application/x-7z-compressed",
            "application/x-rar-compressed", "application/protobuf",
            "application/x-protobuf", "application/grpc", "multipart/form-data");

    private static volatile AgentConfig config;
    private static volatile boolean localEnabled;
    private static volatile boolean serverEnabled = true;
    private static volatile int maxBodyBytes = 256 * 1024;
    private static volatile int maxEntries = 200;
    private static volatile boolean started;

    private RecordingRuntime() {
    }

    public static void configure(AgentConfig agentConfig) {
        config = agentConfig;
        localEnabled = agentConfig.isRecordEnabled();
        maxBodyBytes = agentConfig.getRecordMaxBodyBytes();
        maxEntries = agentConfig.getRecordMaxEntries();
        if (!localEnabled) {
            return;
        }
        MockAgent.log("[recording] enabled locally: maxBody=" + maxBodyBytes
                + "B maxEntries=" + maxEntries + " (platform heartbeat may pause it)");
        startUploader();
        Runtime.getRuntime().addShutdownHook(
                new Thread(RecordingRuntime::flushOnExit, "mock-agent-recording-flush"));
    }

    /** Effective capture switch. Read by every interceptor before doing any work. */
    public static boolean active() {
        return localEnabled && serverEnabled && config != null
                && MockGate.isAllowed() && !HttpForwarder.isForwarding();
    }

    public static boolean isLocalEnabled() {
        return localEnabled;
    }

    /** Body cap shared with interceptors so they can stop reading early. */
    public static int maxBodyBytes() {
        return maxBodyBytes;
    }

    /** Applies the per-environment switch and caps sent by the platform heartbeat. */
    public static void applyServerConfig(JsonNode recording) {
        if (!localEnabled || recording == null || !recording.isObject()) {
            return;
        }
        boolean wasEnabled = serverEnabled;
        serverEnabled = recording.path("enabled").asBoolean(false);
        int serverMaxBody = recording.path("maxBodyBytes").asInt(maxBodyBytes);
        if (serverMaxBody > 0) {
            maxBodyBytes = Math.min(maxBodyBytes, clamp(serverMaxBody, 1024, 1024 * 1024));
        }
        int serverMaxEntries = recording.path("maxEntries").asInt(maxEntries);
        if (serverMaxEntries > 0) {
            maxEntries = Math.min(maxEntries, clamp(serverMaxEntries, 1, 5000));
        }
        if (wasEnabled != serverEnabled) {
            MockAgent.log("[recording] platform switch -> " + (serverEnabled ? "on" : "off"));
        }
    }

    /**
     * Records one exchange. All arguments are raw; redaction and size limits happen here so each
     * client interceptor only has to collect the bytes it already has.
     */
    public static void record(String method, URI uri,
                              Map<String, List<String>> requestHeaders, byte[] requestBody,
                              boolean requestSkipped,
                              int status, Map<String, List<String>> responseHeaders, byte[] responseBody,
                              boolean responseSkipped, long durationMs) {
        if (!active() || uri == null) {
            return;
        }
        try {
            String responseType = firstHeader(responseHeaders, "content-type");
            String requestType = firstHeader(requestHeaders, "content-type");
            Body request = body(requestBody, requestSkipped, requestType);
            Body response = body(responseBody, responseSkipped, responseType);

            RecordedExchange exchange = new RecordedExchange();
            exchange.method = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
            exchange.path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                    ? "/" : uri.getRawPath();
            exchange.query = Redactor.query(uri.getRawQuery());
            exchange.targetHost = targetHost(uri);
            exchange.requestHeaders = Redactor.headers(requestHeaders);
            exchange.requestBody = request.text;
            exchange.requestTruncated = request.truncated;
            exchange.requestSkipped = request.skipped;
            exchange.status = status;
            exchange.responseHeaders = Redactor.headers(responseHeaders);
            exchange.responseBody = response.text;
            exchange.responseTruncated = response.truncated;
            exchange.responseSkipped = response.skipped;
            exchange.contentType = responseType;
            exchange.durationMs = Math.max(0, durationMs);

            synchronized (QUEUE_LOCK) {
                QUEUE.addLast(exchange);
                while (QUEUE.size() > Math.max(1, maxEntries)) {
                    QUEUE.removeFirst();
                    DROPPED.incrementAndGet();
                }
                QUEUE_LOCK.notifyAll();
            }
        } catch (Throwable t) {
            MockAgent.log("[recording] unable to capture " + method + " " + uri + ": " + t);
        }
    }

    private static Body body(byte[] data, boolean skippedFlag, String contentType) {
        if (skippedFlag || data == null) {
            return new Body(null, false, skippedFlag);
        }
        if (isBinary(contentType, data)) {
            return new Body(null, false, true);
        }
        int limit = maxBodyBytes;
        boolean truncated = data.length > limit;
        byte[] slice = truncated ? Arrays.copyOf(data, limit) : data;
        String text = new String(slice, StandardCharsets.UTF_8);
        return new Body(Redactor.body(text, contentType), truncated, false);
    }

    private static boolean isBinary(String contentType, byte[] data) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (type.startsWith("image/") || type.startsWith("audio/") || type.startsWith("video/")
                || BINARY_TYPES.stream().anyMatch(type::startsWith)) {
            return true;
        }
        int limit = Math.min(data.length, 1024);
        for (int i = 0; i < limit; i++) {
            if (data[i] == 0) {
                return true;
            }
        }
        return false;
    }

    private static String firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (name.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static String targetHost(URI uri) {
        if (uri.getHost() == null) {
            return null;
        }
        int port = uri.getPort();
        if (port <= 0 || port == 80 || port == 443) {
            return uri.getHost();
        }
        return uri.getHost() + ":" + port;
    }

    private static void startUploader() {
        synchronized (QUEUE_LOCK) {
            if (started) {
                return;
            }
            started = true;
        }
        Thread thread = new Thread(RecordingRuntime::uploadLoop, "mock-agent-recording-uploader");
        thread.setDaemon(true);
        thread.start();
    }

    private static void uploadLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                synchronized (QUEUE_LOCK) {
                    if (QUEUE.isEmpty()) {
                        QUEUE_LOCK.wait(5000);
                    }
                }
                if (!QUEUE.isEmpty() && active()) {
                    uploadBatch();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                MockAgent.log("[recording] upload loop error: " + t);
                sleepQuietly();
            }
        }
    }

    private static void uploadBatch() {
        AgentConfig current = config;
        if (current == null) {
            return;
        }
        List<RecordedExchange> batch;
        synchronized (QUEUE_LOCK) {
            batch = new ArrayList<>();
            while (!QUEUE.isEmpty() && batch.size() < 20) {
                batch.add(QUEUE.removeFirst());
            }
        }
        if (batch.isEmpty()) {
            return;
        }
        try {
            Map<String, Object> payload = Map.of(
                    "projectCode", current.getProjectCode(),
                    "environment", current.getEnvironment(),
                    "agentId", current.getLogicalAgentId(),
                    "records", batch);
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(current.getServer() + "/api/agent/recordings"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-Mock-Record-Switch", localEnabled ? "on" : "off")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(MAPPER.writeValueAsBytes(payload)))
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                requeue(batch);
                long failures = UPLOAD_FAILURES.incrementAndGet();
                if (failures == 1 || failures % 20 == 0) {
                    MockAgent.log("[recording] upload rejected with HTTP " + response.statusCode()
                            + " (batch " + batch.size() + ")");
                }
            }
        } catch (Exception e) {
            requeue(batch);
            long failures = UPLOAD_FAILURES.incrementAndGet();
            if (failures == 1 || failures % 20 == 0) {
                MockAgent.log("[recording] upload failed: " + e.getMessage());
            }
        }
    }

    private static void requeue(List<RecordedExchange> batch) {
        synchronized (QUEUE_LOCK) {
            for (int i = batch.size() - 1; i >= 0; i--) {
                QUEUE.addFirst(batch.get(i));
            }
            while (QUEUE.size() > Math.max(1, maxEntries)) {
                QUEUE.removeLast();
                DROPPED.incrementAndGet();
            }
        }
    }

    private static void flushOnExit() {
        if (!localEnabled) {
            return;
        }
        for (int i = 0; i < 3 && !QUEUE.isEmpty(); i++) {
            uploadBatch();
        }
    }

    private static void sleepQuietly() {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static int clamp(int value, int min, int max) {
        return Math.min(max, Math.max(min, value));
    }

    private record Body(String text, boolean truncated, boolean skipped) {
    }
}
