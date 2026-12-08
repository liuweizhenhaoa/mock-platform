package com.example.mockagent;

import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agent-side access configuration.
 *
 * <p>Values are layered, lowest priority first: built-in defaults, config file, environment
 * variables, then {@code -javaagent} startup arguments. The config file is a Java
 * {@code .properties} file whose path comes from the {@code config=} startup argument or the
 * {@code MOCK_AGENT_CONFIG} environment variable.</p>
 *
 * <p>The token may reference environment variables (for example {@code token=${MOCK_TOKEN}}), so
 * plaintext secrets are not required in the config file or on the command line.</p>
 */
public final class AgentConfig {

    public static final String ENV_CONFIG = "MOCK_AGENT_CONFIG";

    private static final String DEFAULT_SERVER = "http://localhost:8081";
    private static final String DEFAULT_PROJECT = "DEMO";
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private final boolean enabled;
    private final String server;
    private final String projectCode;
    private final int refreshSeconds;
    private final int heartbeatSeconds;
    private final String token;
    private final String environment;
    private final String agentId;

    private AgentConfig(boolean enabled, String server, String projectCode, int refreshSeconds,
                        int heartbeatSeconds, String token, String environment, String agentId) {
        this.enabled = enabled;
        this.server = server;
        this.projectCode = projectCode;
        this.refreshSeconds = refreshSeconds;
        this.heartbeatSeconds = heartbeatSeconds;
        this.token = token;
        this.environment = environment;
        this.agentId = agentId;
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

        String token = resolvePlaceholders(values.get("token"), environmentVariables);
        return new AgentConfig(
                parseBoolean(values.get("enabled"), true, "enabled"),
                normalizeServer(values.get("server")),
                firstNonBlank(values.get("project"), DEFAULT_PROJECT),
                Math.max(0, parseInt(values.get("refreshSeconds"), 3)),
                clampHeartbeat(parseInt(values.get("heartbeatSeconds"), 10)),
                token == null ? "" : token.trim(),
                values.getOrDefault("environment", "").trim(),
                values.getOrDefault("agentId", "").trim());
    }

    /**
     * Validates the effective access configuration.
     *
     * <p>A disabled agent never validates or reports. An enabled agent may omit the token only
     * when it talks to loopback: the platform trusts loopback requests solely in its local
     * no-login mode, which is equivalent to the current no-login experience. A non-loopback
     * target without a token is a configuration error and must fail loudly instead of silently
     * sending unauthenticated heartbeats that the platform will reject with 401.</p>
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
        if (isTokenBlank() && !isLoopback()) {
            throw new IllegalStateException("mock-agent base_url '" + server
                    + "' is not loopback but no token is configured. Set token=<environment agent token>, "
                    + "MOCK_AGENT_TOKEN, or token=${MOCK_TOKEN} in the config file. "
                    + "A token may be omitted only for loopback base_url in local no-login mode.");
        }
    }

    private static Map<String, String> defaults() {
        Map<String, String> values = new LinkedHashMap<>();
        values.put("enabled", "true");
        values.put("server", DEFAULT_SERVER);
        values.put("project", DEFAULT_PROJECT);
        values.put("refreshSeconds", "3");
        values.put("heartbeatSeconds", "10");
        values.put("token", "");
        values.put("environment", "");
        values.put("agentId", "");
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
        apply(values, "token", env.get("MOCK_AGENT_TOKEN"));
        apply(values, "environment", firstNonBlank(env.get("MOCK_AGENT_ENVIRONMENT"), env.get("MOCK_AGENT_ENV")));
        apply(values, "agentId", env.get("MOCK_AGENT_AGENT_ID"));
        apply(values, "refreshSeconds", env.get("MOCK_AGENT_REFRESH_SECONDS"));
        apply(values, "heartbeatSeconds", env.get("MOCK_AGENT_HEARTBEAT_SECONDS"));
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
            case "config", "configfile", "config_file" -> "config";
            default -> null;
        };
    }

    private static String resolvePlaceholders(String value, Map<String, String> env) {
        if (value == null || !value.contains("${")) {
            return value;
        }
        Matcher matcher = PLACEHOLDER.matcher(value);
        StringBuilder resolved = new StringBuilder();
        while (matcher.find()) {
            String name = matcher.group(1).trim();
            String replacement = env.get(name);
            if (replacement == null) {
                replacement = System.getProperty(name);
            }
            if (replacement == null) {
                MockAgent.log("unresolved token placeholder ${" + name + "} in agent configuration");
                replacement = "";
            }
            matcher.appendReplacement(resolved, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(resolved);
        return resolved.toString();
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

    public String getToken() {
        return token;
    }

    public boolean isTokenBlank() {
        return token == null || token.isBlank();
    }

    /** Environment code; blank means the project default is used. */
    public String getEnvironment() {
        return environment;
    }

    /** Optional stable agent identity used for annotation drafts; blank derives one. */
    public String getAgentId() {
        return agentId;
    }

    /** True when the configured base URL host is loopback. */
    public boolean isLoopback() {
        try {
            String host = URI.create(server).getHost();
            if (host == null) {
                return false;
            }
            String normalized = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(normalized)
                    || "127.0.0.1".equals(normalized)
                    || "::1".equals(normalized)
                    || "[::1]".equals(normalized)
                    || "0:0:0:0:0:0:0:1".equals(normalized);
        } catch (IllegalArgumentException e) {
            return false;
        }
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
                + ", token=" + (isTokenBlank() ? "<unset>" : "<set>");
    }
}
