package com.example.mockagent;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends agent heartbeats to the platform.
 *
 * <p>All network and serialization errors are logged locally and never propagate. The heartbeat
 * runs on a daemon thread, so it cannot block or keep the business JVM alive.</p>
 */
public final class AgentStatusReporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final Instant STARTED_AT = Instant.now();
    private static final long PID = ProcessHandle.current().pid();
    /** Unique per JVM start: host|pid|startTime. The logical agentId deliberately stays stable. */
    private static final String INSTANCE_ID = resolveHostname() + "|" + PID + "|" + STARTED_AT.toEpochMilli();
    private static volatile String hostname;
    private static volatile String version;
    private static volatile String logicalAgentId;
    private static volatile boolean shutdownHookRegistered;

    private static final Object START_LOCK = new Object();

    private static volatile AgentConfig config;
    private static volatile boolean started;
    private static volatile Instant lastRefreshAt;
    private static volatile int loadedRules;
    private static volatile int instrumentedClasses;
    private static volatile List<RuleValidator.RuleStatus> ruleStatuses = List.of();

    private AgentStatusReporter() {
    }

    public static void start(AgentConfig agentConfig) {
        synchronized (START_LOCK) {
            if (started) {
                return;
            }
            config = agentConfig;
            logicalAgentId = agentConfig.getLogicalAgentId();
            started = true;
            if (!shutdownHookRegistered) {
                shutdownHookRegistered = true;
                Runtime.getRuntime().addShutdownHook(
                        new Thread(AgentStatusReporter::reportOffline, "mock-agent-offline"));
            }
            Thread thread = new Thread(AgentStatusReporter::heartbeatLoop, "mock-agent-heartbeat");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /** Package-private for tests: verifies a disabled agent never starts reporting. */
    static boolean isStarted() {
        return started;
    }

    public static void recordRefresh(List<MethodRule> rules, List<RuleValidator.RuleStatus> statuses) {
        loadedRules = rules == null ? 0 : rules.size();
        ruleStatuses = statuses == null ? List.of() : List.copyOf(statuses);
        lastRefreshAt = Instant.now();
        requestReport();
    }

    public static void setInstrumentedClasses(int count) {
        if (instrumentedClasses != count) {
            instrumentedClasses = Math.max(0, count);
            requestReport();
        }
    }

    public static String agentId() {
        return logicalAgentId;
    }

    static String instanceId() {
        return INSTANCE_ID;
    }

    private static void heartbeatLoop() {
        AgentConfig current = config;
        if (current == null) {
            return;
        }
        reportOnce();
        long intervalMillis = Math.max(1, current.getHeartbeatSeconds()) * 1000L;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(intervalMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            reportOnce();
        }
    }

    private static void requestReport() {
        if (!started) {
            return;
        }
        Thread thread = new Thread(AgentStatusReporter::reportOnce, "mock-agent-heartbeat-now");
        thread.setDaemon(true);
        thread.start();
    }

    private static void reportOnce() {
        AgentConfig current = config;
        if (current == null) {
            return;
        }
        try {
            if (hostname == null) {
                hostname = resolveHostname();
            }
            if (version == null) {
                version = resolveVersion();
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("projectCode", current.getProjectCode());
            payload.put("agentId", logicalAgentId);
            payload.put("instanceId", INSTANCE_ID);
            payload.put("pid", PID);
            payload.put("hostname", hostname);
            payload.put("startedAt", STARTED_AT.toString());
            payload.put("lastRefreshAt", lastRefreshAt == null ? null : lastRefreshAt.toString());
            payload.put("heartbeatSeconds", current.getHeartbeatSeconds());
            payload.put("loadedRules", loadedRules);
            payload.put("instrumentedClasses", instrumentedClasses);
            payload.put("version", version);
            payload.put("environment", current.getEnvironment());
            payload.put("recordingLocalEnabled",
                    com.example.mockagent.record.RecordingRuntime.isLocalEnabled());
            List<Map<String, Object>> statusPayload = new ArrayList<>();
            for (RuleValidator.RuleStatus status : ruleStatuses) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("ruleId", status.ruleId());
                item.put("status", status.status());
                item.put("message", status.message());
                statusPayload.add(item);
            }
            payload.put("ruleStatuses", statusPayload);

            HttpRequest.Builder builder = HttpRequest.newBuilder(
                            URI.create(current.getServer() + "/api/agent/heartbeat"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/json");
            HttpRequest request = builder
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                MockAgent.log("heartbeat rejected with HTTP " + response.statusCode());
            } else if (com.example.mockagent.record.RecordingRuntime.isLocalEnabled()
                    && response.body() != null && !response.body().isBlank()) {
                // The platform owns the per-environment switch. A probe without the local
                // recordEnabled flag never reaches this branch and never captures anything.
                com.example.mockagent.record.RecordingRuntime.applyServerConfig(
                        MAPPER.readTree(response.body()).path("recording"));
            }
        } catch (Exception e) {
            MockAgent.log("unable to report heartbeat: " + e.getMessage());
        }
    }

    /**
     * Best-effort graceful shutdown report. A crashed JVM cannot run this hook; the platform's
     * TTL fallback covers that case. The hook never blocks exit for more than the request timeout.
     */
    private static void reportOffline() {
        AgentConfig current = config;
        if (!started || current == null) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("projectCode", current.getProjectCode());
            payload.put("agentId", logicalAgentId);
            payload.put("instanceId", INSTANCE_ID);
            payload.put("environment", current.getEnvironment());
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create(current.getServer() + "/api/agent/offline"))
                    .timeout(Duration.ofSeconds(1))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(payload)))
                    .build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                MockAgent.log("offline report rejected with HTTP " + response.statusCode());
            }
        } catch (Exception e) {
            MockAgent.log("unable to report offline: " + e.getMessage());
        }
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static String resolveVersion() {
        Package pkg = AgentStatusReporter.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return version == null || version.isBlank() ? "dev" : version;
    }
}
