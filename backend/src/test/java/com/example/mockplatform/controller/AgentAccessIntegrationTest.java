package com.example.mockplatform.controller;

import com.example.mockplatform.entity.AgentStatus;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.AgentStatusRepository;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP-level access matrix for /api/agent/** in local no-login mode. MockMvc requests originate
 * from 127.0.0.1, which is exactly the trusted loopback path used by a locally running agent.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:agentcfg-local;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class AgentAccessIntegrationTest {

    private static final String PROJECT = "AGENTCFG";
    private static final String DEFAULT_TOKEN = "d".repeat(64);
    private static final String DEV_TOKEN = "v".repeat(64);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private EnvironmentRepository environmentRepository;

    @Autowired
    private AgentStatusRepository agentStatusRepository;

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

        environment("default", DEFAULT_TOKEN, true);
        environment("dev", DEV_TOKEN, false);
    }

    @Test
    void tokenlessLoopbackHeartbeatIsAcceptedInLocalMode() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-local", "default")))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Agent-Token-Mode", "LOCAL_LOOPBACK"));
    }

    @Test
    void explicitEnvironmentTokenIsValidatedAndTargetsItsEnvironment() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .header("X-Agent-Token", DEV_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-dev", "dev")))
                .andExpect(status().isAccepted())
                .andExpect(header().string("X-Agent-Token-Mode", "ENVIRONMENT"));

        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(projectId, "agent-dev")
                .orElseThrow();
        assertThat(status.getEnvironment()).isEqualTo("dev");
    }

    @Test
    void wrongTokenIsRejectedEvenOnLoopback() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .header("Host", "localhost")
                        .header("X-Agent-Token", "wrong")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(heartbeat("agent-wrong", "default")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void rulesFetchUsesTheRequestedEnvironment() throws Exception {
        mockMvc.perform(get("/api/agent/rules")
                        .header("Host", "localhost")
                        .param("projectCode", PROJECT)
                        .param("environment", "dev")
                        .header("X-Agent-Token", DEV_TOKEN))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Agent-Token-Mode", "ENVIRONMENT"));
    }

    private Environment environment(String code, String agentToken, boolean isDefault) {
        return environmentRepository.findByProjectIdAndCode(projectId, code).orElseGet(() -> {
            Environment environment = new Environment();
            environment.setProjectId(projectId);
            environment.setCode(code);
            environment.setName(code);
            environment.setDefault(isDefault);
            environment.setAgentToken(agentToken);
            return environmentRepository.save(environment);
        });
    }

    private String heartbeat(String agentId, String environment) {
        return """
                {"projectCode":"%s","agentId":"%s","environment":"%s",
                 "hostname":"localhost","heartbeatSeconds":10,"loadedRules":0}
                """.formatted(PROJECT, agentId, environment);
    }
}
