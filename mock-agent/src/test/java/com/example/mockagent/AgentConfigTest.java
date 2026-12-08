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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
        assertThat(config.isTokenBlank()).isTrue();
        assertThat(config.isLoopback()).isTrue();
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
    void loopbackWithoutTokenIsAllowedForTheLocalNoLoginMode() {
        for (String baseUrl : new String[]{"http://localhost:8081", "http://127.0.0.1:8081",
                "http://[::1]:8081", "localhost:8081"}) {
            AgentConfig config = AgentConfig.parse("base_url=" + baseUrl, Map.of());

            assertThat(config.isLoopback()).as(baseUrl).isTrue();
            assertThat(config.isTokenBlank()).isTrue();
            assertThatCode(config::validate).as(baseUrl).doesNotThrowAnyException();
        }
    }

    @Test
    void nonLoopbackWithoutTokenIsRejectedLoudly() {
        AgentConfig config = AgentConfig.parse("base_url=http://mock.example.com:8081", Map.of());

        assertThat(config.isLoopback()).isFalse();
        assertThatThrownBy(config::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not loopback")
                .hasMessageContaining("no token");
    }

    @Test
    void explicitTokenAllowsASharedEnvironment() {
        AgentConfig config = AgentConfig.parse(
                "base_url=http://mock.example.com:8081,token=shared-secret", Map.of());

        assertThat(config.getToken()).isEqualTo("shared-secret");
        assertThatCode(config::validate).doesNotThrowAnyException();
    }

    @Test
    void legacyTokenOptionStillWorks() {
        AgentConfig config = AgentConfig.parse(
                "server=http://127.0.0.1:18081,projectCode=LEGACY,agentToken=old-token,environment=dev",
                Map.of());

        assertThat(config.getServer()).isEqualTo("http://127.0.0.1:18081");
        assertThat(config.getProjectCode()).isEqualTo("LEGACY");
        assertThat(config.getToken()).isEqualTo("old-token");
        assertThat(config.getEnvironment()).isEqualTo("dev");
    }

    @Test
    void tokenPlaceholderIsResolvedFromTheEnvironment() {
        AgentConfig config = AgentConfig.parse("token=${MOCK_TOKEN}", Map.of("MOCK_TOKEN", "from-env"));

        assertThat(config.getToken()).isEqualTo("from-env");
    }

    @Test
    void unresolvedTokenPlaceholderBecomesBlankAndFailsForRemoteTargets() {
        AgentConfig config = AgentConfig.parse(
                "base_url=http://mock.example.com:8081,token=${MISSING_TOKEN}", Map.of());

        assertThat(config.isTokenBlank()).isTrue();
        assertThatThrownBy(config::validate).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void configFileProvidesValuesAndEnvironmentReferences() throws IOException {
        Path file = writeConfig("""
                enabled=true
                base_url=http://127.0.0.1:8081
                project=PAY
                environment=staging
                token=${MOCK_TOKEN}
                refreshSeconds=7
                heartbeatSeconds=20
                """);

        AgentConfig config = AgentConfig.parse("config=" + file,
                Map.of("MOCK_TOKEN", "file-env-token"));

        assertThat(config.getProjectCode()).isEqualTo("PAY");
        assertThat(config.getEnvironment()).isEqualTo("staging");
        assertThat(config.getToken()).isEqualTo("file-env-token");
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
                token=file-token
                environment=file-env
                """);

        AgentConfig fileOnly = AgentConfig.parse("config=" + file, Map.of());
        assertThat(fileOnly.getToken()).isEqualTo("file-token");

        Map<String, String> env = new LinkedHashMap<>();
        env.put("MOCK_AGENT_TOKEN", "env-token");
        AgentConfig fromEnv = AgentConfig.parse("config=" + file, env);
        assertThat(fromEnv.getToken()).isEqualTo("env-token");

        AgentConfig fromArgs = AgentConfig.parse(
                "config=" + file + ",token=arg-token,environment=arg-env", env);
        assertThat(fromArgs.getToken()).isEqualTo("arg-token");
        assertThat(fromArgs.getEnvironment()).isEqualTo("arg-env");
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
