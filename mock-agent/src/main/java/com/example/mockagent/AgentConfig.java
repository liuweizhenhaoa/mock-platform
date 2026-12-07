package com.example.mockagent;

public final class AgentConfig {

    private final String server;
    private final String projectCode;
    private final int refreshSeconds;
    private final int heartbeatSeconds;
    private final String token;
    private final String environment;
    private final String agentId;

    private AgentConfig(String server, String projectCode, int refreshSeconds,
                        int heartbeatSeconds, String token, String environment, String agentId) {
        this.server = server;
        this.projectCode = projectCode;
        this.refreshSeconds = refreshSeconds;
        this.heartbeatSeconds = heartbeatSeconds;
        this.token = token;
        this.environment = environment;
        this.agentId = agentId;
    }

    public static AgentConfig parse(String args) {
        String server = "http://localhost:8081";
        String projectCode = "DEMO";
        int refreshSeconds = 3;
        int heartbeatSeconds = 10;
        String token = "";
        String environment = "";
        String agentId = "";
        if (args != null && !args.isBlank()) {
            for (String part : args.split("[,;]")) {
                String[] pair = part.split("=", 2);
                if (pair.length != 2) {
                    continue;
                }
                String key = pair[0].trim();
                String value = pair[1].trim();
                switch (key) {
                    case "server" -> server = stripTrailingSlash(value);
                    case "projectCode", "project" -> projectCode = value;
                    case "token", "agentToken" -> token = value;
                    case "environment", "env" -> environment = value;
                    case "agentId", "agent" -> agentId = value;
                    case "refreshSeconds" -> refreshSeconds = Math.max(0, parseInt(value, 3));
                    case "heartbeatSeconds" -> heartbeatSeconds = clampHeartbeat(parseInt(value, 10));
                    default -> MockAgent.log("unknown agent option: " + key);
                }
            }
        }
        return new AgentConfig(server, projectCode, refreshSeconds, heartbeatSeconds, token, environment, agentId);
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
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

    public String getServer() {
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

    /** Environment code; blank means the project default is used. */
    public String getEnvironment() {
        return environment;
    }

    /** Optional stable agent identity used for annotation drafts; blank derives one. */
    public String getAgentId() {
        return agentId;
    }

    @Override
    public String toString() {
        return "server=" + server + ", projectCode=" + projectCode + ", refreshSeconds=" + refreshSeconds
                + ", heartbeatSeconds=" + heartbeatSeconds
                + ", environment=" + (environment == null || environment.isBlank() ? "<default>" : environment)
                + ", agentId=" + (agentId == null || agentId.isBlank() ? "<derived>" : agentId)
                + ", token=" + (token == null || token.isBlank() ? "<unset>" : "<set>");
    }
}
