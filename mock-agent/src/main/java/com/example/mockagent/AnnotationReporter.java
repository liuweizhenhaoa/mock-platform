package com.example.mockagent;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reports the startup annotation scan to the platform on a daemon thread.
 *
 * <p>Reporting is retried because the platform may still be starting up. Failures are logged and
 * never block business startup.</p>
 */
public final class AnnotationReporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final int ATTEMPTS = 10;

    private AnnotationReporter() {
    }

    public static void start(AgentConfig config, AnnotationScanner.ScanResult scanResult) {
        if (scanResult.annotations().isEmpty()) {
            return;
        }
        Thread thread = new Thread(() -> reportWithRetry(config, scanResult),
                "mock-agent-annotation-report");
        thread.setDaemon(true);
        thread.start();
    }

    static void reportWithRetry(AgentConfig config, AnnotationScanner.ScanResult scanResult) {
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            try {
                if (report(config, scanResult)) {
                    return;
                }
            } catch (Exception e) {
                MockAgent.log("annotation report attempt " + attempt + "/" + ATTEMPTS
                        + " failed: " + e.getMessage());
            }
            if (attempt < ATTEMPTS) {
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        MockAgent.log("could not report @Mock annotation scan; platform will miss drafts");
    }

    private static boolean report(AgentConfig config, AnnotationScanner.ScanResult scanResult)
            throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("projectCode", config.getProjectCode());
        payload.put("agentId", annotationAgentId(config));
        payload.put("environment", config.getEnvironment());
        List<Map<String, Object>> annotations = new ArrayList<>();
        for (AnnotationScanner.ScannedAnnotation annotation : scanResult.annotations()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("className", annotation.className());
            item.put("methodName", annotation.methodName());
            item.put("signature", annotation.signature());
            item.put("paramTypes", annotation.paramTypes());
            item.put("returnType", annotation.returnType());
            item.put("returnJson", annotation.returnJson());
            annotations.add(item);
        }
        payload.put("annotations", annotations);

        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create(config.getServer() + "/api/agent/annotations"))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json");
        HttpRequest request = builder
                .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                .build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            MockAgent.log("reported " + annotations.size() + " @Mock method(s): " + response.body());
            return true;
        }
        MockAgent.log("annotation report rejected with HTTP " + response.statusCode()
                + ": " + response.body());
        return false;
    }

    /**
     * Annotation ownership and the heartbeat share the same stable logical agent identity, so a
     * restart keeps one platform row and can still recognize removed annotations as orphaned.
     */
    static String annotationAgentId(AgentConfig config) {
        return config.getLogicalAgentId();
    }
}
