package com.example.mockagent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class AgentConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void defaultsKeepTheLegacyBehaviour() {
        AgentConfig config = AgentConfig.parse(null, Map.of());

        assertThat(config.isEnabled()).isTrue();
        assertThat(config.getBaseUrl()).isEqualTo("http://localhost:8081");
        assertThat(config.getProjectCode()).isEqualTo("DEMO");
        assertThat(config.getRefreshSeconds()).isEqualTo(3);
        assertThat(config.getHeartbeatSeconds()).isEqualTo(10);
        assertThat(config.getEnvironment()).isEmpty();
        assertThat(config.getAgentId()).isEmpty();
        assertThatCode(config::validate).doesNotThrowAnyException();
    }

    @Test
    void enabledFalseIsANoOpEvenWithAnUnusableRemoteTarget() {
        AgentConfig config = AgentConfig.parse(
                "enabled=false,base_url=http://mock.example.com:8081,project=PAY", Map.of());

        assertThat(config.isEnabled()).isFalse();
        assertThatCode(config::validate).doesNotThrowAnyException();
    }

    @Test
    void remoteTargetIsAcceptedWithoutAnyCredential() {
        for (String baseUrl : new String[]{"http://mock.example.com:8081", "http://localhost:8081",
                "http://127.0.0.1:8081", "http://[::1]:8081", "localhost:8081"}) {
            AgentConfig config = AgentConfig.parse("base_url=" + baseUrl, Map.of());

            assertThatCode(config::validate).as(baseUrl).doesNotThrowAnyException();
        }
    }

    @Test
    void legacyTokenOptionsAreIgnored() {
        AgentConfig config = AgentConfig.parse(
                "server=http://127.0.0.1:18081,projectCode=LEGACY,agentToken=old-token,"
                        + "token=legacy-secret,environment=dev",
                Map.of());

        assertThat(config.getServer()).isEqualTo("http://127.0.0.1:18081");
        assertThat(config.getProjectCode()).isEqualTo("LEGACY");
        assertThat(config.getEnvironment()).isEqualTo("dev");
        // The removed token option must not leak into the effective configuration.
        assertThat(config.toString()).doesNotContain("legacy-secret").doesNotContain("old-token");
    }

    @Test
    void environmentVariablesForTheRemovedTokenAreIgnored() {
        AgentConfig config = AgentConfig.parse(null, Map.of("MOCK_AGENT_TOKEN", "env-secret"));

        assertThat(config.getProjectCode()).isEqualTo("DEMO");
        assertThat(config.toString()).doesNotContain("env-secret");
        assertThatCode(config::validate).doesNotThrowAnyException();
    }

    @Test
    void configFileProvidesValues() throws IOException {
        Path file = writeConfig("""
                enabled=true
                base_url=http://127.0.0.1:8081
                project=PAY
                environment=staging
                refreshSeconds=7
                heartbeatSeconds=20
                agentId=agent-pay-staging
                """);

        AgentConfig config = AgentConfig.parse("config=" + file, Map.of());

        assertThat(config.getProjectCode()).isEqualTo("PAY");
        assertThat(config.getEnvironment()).isEqualTo("staging");
        assertThat(config.getAgentId()).isEqualTo("agent-pay-staging");
        assertThat(config.getRefreshSeconds()).isEqualTo(7);
        assertThat(config.getHeartbeatSeconds()).isEqualTo(20);
    }

    @Test
    void configFileCanBeSelectedThroughTheEnvironment() throws IOException {
        Path file = writeConfig("base_url=http://127.0.0.1:18081\nproject=FROM_FILE\n");

        AgentConfig config = AgentConfig.parse(null, Map.of(AgentConfig.ENV_CONFIG, file.toString()));

        assertThat(config.getBaseUrl()).isEqualTo("http://127.0.0.1:18081");
        assertThat(config.getProjectCode()).isEqualTo("FROM_FILE");
    }

    @Test
    void precedenceIsArgumentThenEnvironmentThenFile() throws IOException {
        Path file = writeConfig("""
                base_url=http://127.0.0.1:8081
                project=FROM_FILE
                environment=file-env
                """);

        AgentConfig fileOnly = AgentConfig.parse("config=" + file, Map.of());
        assertThat(fileOnly.getProjectCode()).isEqualTo("FROM_FILE");
        assertThat(fileOnly.getEnvironment()).isEqualTo("file-env");

        Map<String, String> env = new LinkedHashMap<>();
        env.put("MOCK_AGENT_PROJECT", "FROM_ENV");
        AgentConfig fromEnv = AgentConfig.parse("config=" + file, env);
        assertThat(fromEnv.getProjectCode()).isEqualTo("FROM_ENV");
        assertThat(fromEnv.getEnvironment()).isEqualTo("file-env");

        AgentConfig fromArgs = AgentConfig.parse(
                "config=" + file + ",project=FROM_ARG,environment=arg-env", env);
        assertThat(fromArgs.getProjectCode()).isEqualTo("FROM_ARG");
        assertThat(fromArgs.getEnvironment()).isEqualTo("arg-env");
    }

    @Test
    void logicalAgentIdPrefersTheExplicitValueAndIsOtherwiseStable() {
        AgentConfig explicit = AgentConfig.parse("agentId=agent-pay", Map.of());
        assertThat(explicit.getLogicalAgentId()).isEqualTo("agent-pay");

        AgentConfig derived = AgentConfig.parse("project=PAY,environment=staging", Map.of());
        assertThat(derived.getLogicalAgentId())
                .startsWith("agent-")
                .isEqualTo(AgentConfig.parse("project=PAY,environment=staging", Map.of()).getLogicalAgentId())
                .isNotEqualTo(AgentConfig.parse("project=PAY,environment=dev", Map.of()).getLogicalAgentId());
    }

    @Test
    void baseUrlIsNormalised() {
        AgentConfig config = AgentConfig.parse("base_url=127.0.0.1:18081/", Map.of());

        assertThat(config.getBaseUrl()).isEqualTo("http://127.0.0.1:18081");
    }

    private Path writeConfig(String content) throws IOException {
        Path file = tempDir.resolve("mock-agent.properties");
        Files.writeString(file, content);
        return file;
    }
}
