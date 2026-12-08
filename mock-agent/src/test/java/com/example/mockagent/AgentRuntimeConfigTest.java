package com.example.mockagent;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeConfigTest {

    @Test
    void disabledAgentNeverStartsHeartbeatReporting() {
        AgentConfig config = AgentConfig.parse("enabled=false", Map.of());

        MockAgent.start(config, null);

        assertThat(AgentStatusReporter.isStarted()).isFalse();
    }

    @Test
    void ruleFetchTargetsTheConfiguredEnvironment() {
        AgentConfig config = AgentConfig.parse(
                "base_url=http://127.0.0.1:18081,project=PAY,environment=staging,token=t", Map.of());

        assertThat(RuleRegistry.rulesUrl(config))
                .isEqualTo("http://127.0.0.1:18081/api/agent/rules?projectCode=PAY&environment=staging");
    }

    @Test
    void ruleFetchOmitsEnvironmentWhenItUsesTheProjectDefault() {
        AgentConfig config = AgentConfig.parse("project=PAY,token=t", Map.of());

        assertThat(RuleRegistry.rulesUrl(config))
                .isEqualTo("http://localhost:8081/api/agent/rules?projectCode=PAY");
    }

    @Test
    void explicitTokenIsSentThroughTheCompatibleHeader() {
        AgentConfig config = AgentConfig.parse("token=secret", Map.of());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:8081/api/agent/hits"));

        RuleRegistry.applyToken(builder, config);

        assertThat(builder.build().headers().firstValue("X-Agent-Token")).hasValue("secret");
    }

    @Test
    void blankTokenSendsNoHeader() {
        AgentConfig config = AgentConfig.parse("base_url=http://127.0.0.1:8081", Map.of());
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:8081/api/agent/hits"));

        RuleRegistry.applyToken(builder, config);

        assertThat(builder.build().headers().firstValue("X-Agent-Token")).isEmpty();
    }
}
