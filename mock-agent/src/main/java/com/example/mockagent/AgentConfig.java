package com.example.mockagent;

import java.io.IOException;
import java.io.Reader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Agent-side registration configuration.
 *
 * <p>Values are layered, lowest priority first: built-in defaults, config file, environment
 * variables, then {@code -javaagent} startup arguments. The config file is a Java
 * {@code .properties} file whose path comes from the {@code config=} startup argument or the
 * {@code MOCK_AGENT_CONFIG} environment variable.</p>
 *
 * <p>Access is configuration based: the agent declares {@code base_url}, {@code project} and
 * {@code environment}; no token is read, sent or required. A legacy {@code token} option is
 * accepted for upgrade compatibility but ignored.</p>
 */
public final class AgentConfig {

    public static final String ENV_CONFIG = "MOCK_AGENT_CONFIG";

    private static final String DEFAULT_SERVER = "http://localhost:8081";
    private static final String DEFAULT_PROJECT = "DEMO";

    private final boolean enabled;
    private final String server;
    private final String projectCode;
    private final int refreshSeconds;
    private final int heartbeatSeconds;
    private final String environment;
    private final String agentId;
    private final boolean httpIntercept;
    private final String httpInterceptClients;
    private final int httpInterceptTimeoutMs;
    private final int httpInterceptMaxResponseBytes;
    private final boolean recordEnabled;
    private final int recordMaxBodyBytes;
    private final int recordMaxEntries;

    private AgentConfig(boolean enabled, String server, String projectCode, int refreshSeconds,
                        int heartbeatSeconds, String environment, String agentId,
                        boolean httpIntercept, String httpInterceptClients, int httpInterceptTimeoutMs,
                        int httpInterceptMaxResponseBytes,
                        boolean recordEnabled, int recordMaxBodyBytes, int recordMaxEntries) {
        this.enabled = enabled;
        this.server = server;
        this.projectCode = projectCode;
        this.refreshSeconds = refreshSeconds;
        this.heartbeatSeconds = heartbeatSeconds;
        this.environment = environment;
        this.agentId = agentId;
        this.httpIntercept = httpIntercept;
        this.httpInterceptClients = httpInterceptClients;
        this.httpInterceptTimeoutMs = httpInterceptTimeoutMs;
        this.httpInterceptMaxResponseBytes = httpInterceptMaxResponseBytes;
        this.recordEnabled = recordEnabled;
        this.recordMaxBodyBytes = recordMaxBodyBytes;
        this.recordMaxEntries = recordMaxEntries;
    }

    public static AgentConfig parse(String args) {
        return parse(args, System.getenv());
    }

    /**
     * Testable variant with an explicit environment. Kept package-private so production code
     * always reads the process environment.
     */
    static AgentConfig parse(String args, Map<String, String> environmentVariables) {
        Map<String, String> values = defaults();
        Map<String, String> rawArgs = splitArgs(args);

        String configPath = firstNonBlank(rawArgs.get("config"), rawArgs.get("configFile"),
                environmentVariables.get(ENV_CONFIG));
        if (configPath != null) {
            applyAll(values, loadConfigFile(Path.of(configPath)), "config file " + configPath);
        }
        applyEnvironment(values, environmentVariables);
        applyAll(values, rawArgs, "agent argument");

        if (!values.getOrDefault("token", "").isBlank()) {
            MockAgent.log("token option is ignored: access is configured by project/environment");
        }
        return new AgentConfig(
                parseBoolean(values.get("enabled"), true, "enabled"),
                normalizeServer(values.get("server")),
                firstNonBlank(values.get("project"), DEFAULT_PROJECT),
                Math.max(0, parseInt(values.get("refreshSeconds"), 3)),
                clampHeartbeat(parseInt(values.get("heartbeatSeconds"), 10)),
                values.getOrDefault("environment", "").trim(),
                values.getOrDefault("agentId", "").trim(),
                parseBoolean(values.get("httpIntercept"), true, "httpIntercept"),
                normalizeClients(values.get("httpInterceptClients")),
                clampHttpTimeout(parseInt(values.get("httpInterceptTimeoutMs"), 3000)),
                clampResponseBytes(parseInt(values.get("httpInterceptMaxResponseBytes"),
                        4 * 1024 * 1024)),
                parseBoolean(values.get("recordEnabled"), false, "recordEnabled"),
                clampRecordBody(parseInt(values.get("recordMaxBodyBytes"), 256 * 1024)),
                clampRecordEntries(parseInt(values.get("recordMaxEntries"), 200)));
    }

    /**
     * Validates the effective registration configuration.
     *
     * <p>A disabled agent never validates or reports. An enabled agent only needs a usable
     * platform address; there is no credential to check.</p>
     *
     * @throws IllegalStateException when the configuration cannot be used
     */
    public void validate() {
        if (!enabled) {
            return;
        }
        if (server == null || server.isBlank()) {
            throw new IllegalStateException("mock-agent base_url is empty. Configure base_url=...");
        }
    }

    private static Map<String, String> defaults() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("enabled", "true");
        values.put("server", DEFAULT_SERVER);
        values.put("project", DEFAULT_PROJECT);
        values.put("refreshSeconds", "3");
        values.put("heartbeatSeconds", "10");
        values.put("environment", "");
        values.put("agentId", "");
        values.put("httpIntercept", "true");
        values.put("httpInterceptClients", "resttemplate,okhttp,apache4,apache5,feign,webclient");
        values.put("httpInterceptTimeoutMs", "3000");
        values.put("httpInterceptMaxResponseBytes", String.valueOf(4 * 1024 * 1024));
        values.put("recordEnabled", "false");
        values.put("recordMaxBodyBytes", String.valueOf(256 * 1024));
        values.put("recordMaxEntries", "200");
        return values;
    }

    private static Map<String, String> splitArgs(String args) {
        Map<String, String> result = new LinkedHashMap<>();
        if (args == null || args.isBlank()) {
            return result;
        }
        for (String part : args.split("[,;]")) {
            String[] pair = part.split("=", 2);
            if (pair.length != 2) {
                continue;
            }
            result.put(pair[0].trim(), pair[1].trim());
        }
        return result;
    }

    private static Map<String, String> loadConfigFile(Path path) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new IllegalStateException("unable to read mock-agent config file '" + path + "': "
                    + e.getMessage(), e);
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String name : properties.stringPropertyNames()) {
            values.put(name, properties.getProperty(name).trim());
        }
        return values;
    }

    private static void applyEnvironment(Map<String, String> values, Map<String, String> env) {
        apply(values, "enabled", env.get("MOCK_AGENT_ENABLED"));
        apply(values, "server", firstNonBlank(env.get("MOCK_AGENT_BASE_URL"), env.get("MOCK_AGENT_SERVER")));
        apply(values, "project", firstNonBlank(env.get("MOCK_AGENT_PROJECT"), env.get("MOCK_AGENT_PROJECT_CODE")));
        apply(values, "environment", firstNonBlank(env.get("MOCK_AGENT_ENVIRONMENT"), env.get("MOCK_AGENT_ENV")));
        apply(values, "agentId", env.get("MOCK_AGENT_AGENT_ID"));
        apply(values, "refreshSeconds", env.get("MOCK_AGENT_REFRESH_SECONDS"));
        apply(values, "heartbeatSeconds", env.get("MOCK_AGENT_HEARTBEAT_SECONDS"));
        apply(values, "httpIntercept", firstNonBlank(env.get("MOCK_AGENT_HTTP_INTERCEPT"),
                env.get("MOCK_AGENT_HTTP_MOCK")));
        apply(values, "httpInterceptClients", env.get("MOCK_AGENT_HTTP_INTERCEPT_CLIENTS"));
        apply(values, "httpInterceptTimeoutMs", env.get("MOCK_AGENT_HTTP_INTERCEPT_TIMEOUT_MS"));
        apply(values, "httpInterceptMaxResponseBytes",
                env.get("MOCK_AGENT_HTTP_INTERCEPT_MAX_RESPONSE_BYTES"));
        apply(values, "recordEnabled", env.get("MOCK_AGENT_RECORD_ENABLED"));
        apply(values, "recordMaxBodyBytes", env.get("MOCK_AGENT_RECORD_MAX_BODY_BYTES"));
        apply(values, "recordMaxEntries", env.get("MOCK_AGENT_RECORD_MAX_ENTRIES"));
    }

    private static void applyAll(Map<String, String> values, Map<String, String> source, String origin) {
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String canonical = canonicalKey(entry.getKey());
            if (canonical == null) {
                if (!"config".equals(entry.getKey()) && !"configFile".equals(entry.getKey())) {
                    MockAgent.log("unknown agent option in " + origin + ": " + entry.getKey());
                }
                continue;
            }
            if ("config".equals(canonical)) {
                continue;
            }
            apply(values, canonical, entry.getValue());
        }
    }

    private static void apply(Map<String, String> values, String canonicalKey, String value) {
        if (value != null) {
            values.put(canonicalKey, value.trim());
        }
    }

    private static String canonicalKey(String key) {
        if (key == null) {
            return null;
        }
        return switch (key.trim().toLowerCase(Locale.ROOT)) {
            case "enabled" -> "enabled";
            case "server", "base_url", "base-url", "baseurl" -> "server";
            case "project", "projectcode", "project_code" -> "project";
            case "token", "agenttoken", "agent_token" -> "token";
            case "environment", "env" -> "environment";
            case "agentid", "agent", "agent_id" -> "agentId";
            case "refreshseconds", "refresh_seconds", "refresh" -> "refreshSeconds";
            case "heartbeatseconds", "heartbeat_seconds", "heartbeat" -> "heartbeatSeconds";
            case "httpintercept", "http_intercept", "httpmock", "http_mock" -> "httpIntercept";
            case "httpinterceptclients", "http_intercept_clients", "httpclients" -> "httpInterceptClients";
            case "httpintercepttimeoutms", "http_intercept_timeout_ms", "httptimeoutms" -> "httpInterceptTimeoutMs";
            case "httpinterceptmaxresponsebytes", "http_intercept_max_response_bytes",
                    "httpmaxresponsebytes", "maxresponsebytes" -> "httpInterceptMaxResponseBytes";
            case "recordenabled", "record_enabled", "record" -> "recordEnabled";
            case "recordmaxbodybytes", "record_max_body_bytes", "recordbodymax" -> "recordMaxBodyBytes";
            case "recordmaxentries", "record_max_entries", "recordentries" -> "recordMaxEntries";
            case "config", "configfile", "config_file" -> "config";
            default -> null;
        };
    }

    private static String normalizeServer(String value) {
        String server = value == null ? "" : value.trim();
        if (server.isEmpty()) {
            server = DEFAULT_SERVER;
        }
        if (!server.matches("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) {
            server = "http://" + server;
        }
        while (server.endsWith("/")) {
            server = server.substring(0, server.length() - 1);
        }
        return server;
    }

    private static boolean parseBoolean(String value, boolean fallback, String key) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "true", "1", "yes", "on" -> true;
            case "false", "0", "no", "off" -> false;
            default -> {
                MockAgent.log("invalid boolean for " + key + ": '" + value + "', using " + fallback);
                yield fallback;
            }
        };
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int clampHeartbeat(int value) {
        return Math.min(3600, Math.max(1, value));
    }

    private static int clampHttpTimeout(int value) {
        return Math.min(60000, Math.max(100, value));
    }

    /** Responses above this size are not buffered; the real call is used instead. */
    private static int clampResponseBytes(int value) {
        return Math.min(64 * 1024 * 1024, Math.max(1024, value));
    }

    /** Recorded bodies are capped at 1MB; larger values are marked skipped/truncated. */
    private static int clampRecordBody(int value) {
        return Math.min(1024 * 1024, Math.max(1024, value));
    }

    private static int clampRecordEntries(int value) {
        return Math.min(5000, Math.max(1, value));
    }

    /** Comma separated client ids; blanks collapse so callers can test membership directly. */
    private static String normalizeClients(String value) {        if (value == null || value.isBlank()) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (String part : value.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(trimmed);
        }
        return builder.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getServer() {
        return server;
    }

    /** Alias for {@link #getServer()} matching the {@code base_url} option name. */
    public String getBaseUrl() {
        return server;
    }

    public String getProjectCode() {
        return projectCode;
    }

    public int getRefreshSeconds() {
        return refreshSeconds;
    }

    public int getHeartbeatSeconds() {
        return heartbeatSeconds;
    }

    /** Environment code; blank means the project default is used. */
    public String getEnvironment() {
        return environment;
    }

    /** Optional stable agent identity used for annotation drafts; blank derives one. */
    public String getAgentId() {
        return agentId;
    }

    /**
     * Stable logical agent identity. An explicit {@code agentId} wins; otherwise it is derived
     * from host + project + environment + main class (+ OS user), so a restart reports the same
     * logical agent instead of creating a new row. The heartbeat and annotation report share it.
     */
    public String getLogicalAgentId() {
        if (agentId != null && !agentId.isBlank()) {
            return agentId.trim();
        }
        String seed = resolveHostname() + "|" + projectCode + "|"
                + (environment == null ? "" : environment) + "|" + resolveMainClass()
                + "|" + System.getProperty("user.name", "");
        return "agent-" + sha256(seed).substring(0, 24);
    }

    private static String resolveHostname() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown-host";
        }
    }

    private static String resolveMainClass() {
        String command = System.getProperty("sun.java.command", "");
        return command.isBlank() ? "unknown-app" : command.trim().split("\\s+")[0];
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16));
                builder.append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    /** Master switch for rewriting outbound HTTP calls; off means pure pass-through. */
    public boolean isHttpIntercept() {
        return httpIntercept;
    }

    /** Lower-case comma separated client ids enabled for instrumentation. */
    public String getHttpInterceptClients() {
        return httpInterceptClients;
    }

    public boolean isClientEnabled(String clientId) {
        if (httpInterceptClients == null || httpInterceptClients.isBlank()) {
            return false;
        }
        for (String part : httpInterceptClients.split(",")) {
            if (part.trim().equals(clientId)) {
                return true;
            }
        }
        return false;
    }

    public int getHttpInterceptTimeoutMs() {
        return httpInterceptTimeoutMs;
    }

    public int getHttpInterceptMaxResponseBytes() {
        return httpInterceptMaxResponseBytes;
    }

    /** Opt-in capture switch. Off by default and independent from HTTP mock interception. */
    public boolean isRecordEnabled() {
        return recordEnabled;
    }

    public int getRecordMaxBodyBytes() {
        return recordMaxBodyBytes;
    }

    public int getRecordMaxEntries() {
        return recordMaxEntries;
    }

    /**
     * Fallback production detection for platforms that predate the {@code X-Mock-Allowed}
     * signal. The platform header always wins when present.
     */
    public boolean isProductionEnvironment() {
        if (environment == null) {
            return false;
        }
        String normalized = environment.trim().toLowerCase(Locale.ROOT);
        return "prod".equals(normalized) || "production".equals(normalized);
    }

    @Override
    public String toString() {
        return "enabled=" + enabled
                + ", base_url=" + server
                + ", project=" + projectCode
                + ", environment=" + (environment == null || environment.isBlank() ? "<default>" : environment)
                + ", agentId=" + (agentId == null || agentId.isBlank() ? "<derived>" : agentId)
                + ", refreshSeconds=" + refreshSeconds
                + ", heartbeatSeconds=" + heartbeatSeconds
                + ", httpIntercept=" + httpIntercept
                + ", httpInterceptClients=" + httpInterceptClients
                + ", httpInterceptTimeoutMs=" + httpInterceptTimeoutMs
                + ", httpInterceptMaxResponseBytes=" + httpInterceptMaxResponseBytes
                + ", recordEnabled=" + recordEnabled
                + ", recordMaxBodyBytes=" + recordMaxBodyBytes
                + ", recordMaxEntries=" + recordMaxEntries;
    }
}
