package com.example.mockagent;

public final class AgentConfig {

    private final String server;
    private final String projectCode;
    private final int refreshSeconds;

    private AgentConfig(String server, String projectCode, int refreshSeconds) {
        this.server = server;
        this.projectCode = projectCode;
        this.refreshSeconds = refreshSeconds;
    }

    public static AgentConfig parse(String args) {
        String server = "http://localhost:8080";
        String projectCode = "DEMO";
        int refreshSeconds = 3;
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
                    case "refreshSeconds" -> refreshSeconds = Math.max(0, parseInt(value, 3));
                    default -> MockAgent.log("unknown agent option: " + key);
                }
            }
        }
        return new AgentConfig(server, projectCode, refreshSeconds);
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

    public String getServer() {
        return server;
    }

    public String getProjectCode() {
        return projectCode;
    }

    public int getRefreshSeconds() {
        return refreshSeconds;
    }

    @Override
    public String toString() {
        return "server=" + server + ", projectCode=" + projectCode + ", refreshSeconds=" + refreshSeconds;
    }
}
