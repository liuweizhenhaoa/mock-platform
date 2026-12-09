package com.example.mockagent;

import org.junit.jupiter.api.Test;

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
                "base_url=http://127.0.0.1:18081,project=PAY,environment=staging", Map.of());

        assertThat(RuleRegistry.rulesUrl(config))
                .startsWith("http://127.0.0.1:18081/api/agent/rules?projectCode=PAY&environment=staging&agentId=")
                .contains(config.getLogicalAgentId());
    }

    @Test
    void ruleFetchOmitsEnvironmentWhenItUsesTheProjectDefault() {
        AgentConfig config = AgentConfig.parse("project=PAY", Map.of());

        assertThat(RuleRegistry.rulesUrl(config))
                .startsWith("http://localhost:8081/api/agent/rules?projectCode=PAY&agentId=")
                .contains(config.getLogicalAgentId());
    }

    @Test
    void leftoverTokenArgumentDoesNotChangeTheRuleUrl() {
        AgentConfig withToken = AgentConfig.parse("project=PAY,token=legacy-secret", Map.of());
        AgentConfig plain = AgentConfig.parse("project=PAY", Map.of());

        assertThat(RuleRegistry.rulesUrl(withToken)).isEqualTo(RuleRegistry.rulesUrl(plain));
    }
}
