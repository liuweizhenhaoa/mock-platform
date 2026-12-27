package com.example.mockplatform.controller;

import com.example.mockplatform.entity.AgentStatus;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.AgentStatusRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.AgentStatusService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level access matrix for /api/agent/**. Registration is configuration based: no token
 * header or query parameter is required, and the declared environment selects where data lands.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:agentcfg-local;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class AgentAccessIntegrationTest {

    private static final String PROJECT = "AGENTCFG";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private EnvironmentRepository environmentRepository;

    @Autowired
    private AgentStatusRepository agentStatusRepository;

    @Autowired
    private AgentStatusService agentStatusService;

    private Long projectId;

    @BeforeEach
    void setUp() {
        Project project = projectRepository.findByCode(PROJECT).orElseGet(() -> {
            Project created = new Project();
            created.setCode(PROJECT);
            created.setName("Agent Config");
            created.setCreatedAt(Instant.now());
            return projectRepository.save(created);
        });
        projectId = project.getId();

        environment("default", true);
        environment("dev", false);
    }

    @Test
    void tokenlessHeartbeatIsAcceptedAndLandsInTheDefaultEnvironment() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-local", null)))
                .andExpect(status().isAccepted());

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-local")
                .orElseThrow();
        assertThat(status.getEnvironment()).isEqualTo("default");
    }

    @Test
    void configuredEnvironmentIsUsedWithoutAnyToken() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-dev", "dev")))
                .andExpect(status().isAccepted());

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-dev")
                .orElseThrow();
        assertThat(status.getEnvironment()).isEqualTo("dev");
    }

    @Test
    void leftoverTokensAreIgnoredAndDoNotChangeTheDeclaredEnvironment() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .header("X-Agent-Token", "obsolete-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-legacy", "dev")))
                .andExpect(status().isAccepted());

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-legacy")
                .orElseThrow();
        assertThat(status.getEnvironment()).isEqualTo("dev");
    }

    @Test
    void rulesFetchUsesTheRequestedEnvironmentWithoutAToken() throws Exception {
        mockMvc.perform(get("/api/agent/rules")
                        .header("Host", "localhost")
                        .param("projectCode", PROJECT)
                        .param("environment", "dev"))
                .andExpect(status().isOk());
    }

    @Test
    void unknownEnvironmentStillFailsClearly() throws Exception {
        mockMvc.perform(get("/api/agent/rules")
                        .header("Host", "localhost")
                        .param("projectCode", PROJECT)
                        .param("environment", "missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    void restartUpdatesTheSameLogicalAgentRowAndRecordsThePeerAddress() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.2");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-stable", "default", "host|1|100")))
                .andExpect(status().isAccepted());
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-stable", "default", "host|2|200")))
                .andExpect(status().isAccepted());

        assertThat(agentStatusRepository.findByProjectIdOrderByLastHeartbeatAtDesc(projectId))
                .filteredOn(status -> "agent-stable".equals(status.getAgentId()))
                .hasSize(1)
                .first()
                .satisfies(status -> {
                    assertThat(status.getInstanceId()).isEqualTo("host|2|200");
                    // Second heartbeat came from MockMvc's default peer address.
                    assertThat(status.getRemoteIp()).isEqualTo("127.0.0.1");
                });
    }

    @Test
    void gracefulShutdownMarksTheCurrentInstanceOfflineImmediately() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-shutdown", "default", "host|3|300")))
                .andExpect(status().isAccepted());
        mockMvc.perform(post("/api/agent/offline")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"projectCode":"%s","agentId":"agent-shutdown","instanceId":"host|3|300"}
                                """.formatted(PROJECT)))
                .andExpect(status().isAccepted());

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-shutdown").orElseThrow();
        assertThat(status.getOfflineReason()).isEqualTo("SHUTDOWN");
        assertThat(status.getOfflineAt()).isNotNull();
        assertThat(agentStatusService.list(projectId))
                .filteredOn(view -> "agent-shutdown".equals(view.agentId()))
                .first()
                .satisfies(view -> {
                    assertThat(view.online()).isFalse();
                    assertThat(view.offlineReason()).isEqualTo("SHUTDOWN");
                });
    }

    @Test
    void aStaleShutdownHookCannotMarkANewerInstanceOffline() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-restarted", "default", "host|4|400")))
                .andExpect(status().isAccepted());
        mockMvc.perform(post("/api/agent/offline")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"projectCode":"%s","agentId":"agent-restarted","instanceId":"host|old|1"}
                                """.formatted(PROJECT)))
                .andExpect(status().isAccepted());

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-restarted").orElseThrow();
        assertThat(status.getOfflineAt()).isNull();
        assertThat(status.getOfflineReason()).isNull();
    }

    @Test
    void cleanupDeletesStaleHistoryButNeverARecentAgent() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-stale", "default", "host|5|500")))
                .andExpect(status().isAccepted());
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-live", "default", "host|6|600")))
                .andExpect(status().isAccepted());

        AgentStatus stale = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-stale").orElseThrow();
        stale.setLastHeartbeatAt(Instant.now().minus(Duration.ofDays(8)));
        stale.setOfflineAt(Instant.now().minus(Duration.ofDays(8)));
        stale.setOfflineReason("SHUTDOWN");
        agentStatusRepository.save(stale);

        agentStatusService.cleanupOffline();

        assertThat(agentStatusRepository.findByProjectIdAndAgentId(projectId, "agent-stale")).isEmpty();
        assertThat(agentStatusRepository.findByProjectIdAndAgentId(projectId, "agent-live")).isPresent();
    }

    private Environment environment(String code, boolean isDefault) {
        return environmentRepository.findByProjectIdAndCode(projectId, code).orElseGet(() -> {
            Environment environment = new Environment();
            environment.setProjectId(projectId);
            environment.setCode(code);
            environment.setName(code);
            environment.setDefault(isDefault);
            return environmentRepository.save(environment);
        });
    }

    private String heartbeat(String agentId, String environment) {
        return heartbeat(agentId, environment, null);
    }

    /**
     * backlog #10：探针离线历史的自动清理口径要能查询到，供前端容量提示如实展示。
     */
    @Test
    void retentionEndpointReportsAutoCleanupPolicy() throws Exception {
        String body = mockMvc.perform(get("/api/projects/" + projectId + "/agents/retention")
                        .header("Host", "localhost"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(body)
                .contains("\"retentionDays\":7")
                .contains("\"cleanupEnabled\":true")
                .contains("0 40 3 * * *");
    }

    private String heartbeat(String agentId, String environment, String instanceId) {
        String env = environment == null ? "" : ",\"environment\":\"" + environment + "\"";
        String instance = instanceId == null ? "" : ",\"instanceId\":\"" + instanceId + "\"";
        return """
                {"projectCode":"%s","agentId":"%s"%s%s,
                 "hostname":"localhost","heartbeatSeconds":10,"loadedRules":0}
                """.formatted(PROJECT, agentId, instance, env);
    }
}
