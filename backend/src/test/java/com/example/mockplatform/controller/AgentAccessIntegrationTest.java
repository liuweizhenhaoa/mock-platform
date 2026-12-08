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
        String env = environment == null ? "" : ",\"environment\":\"" + environment + "\"";
        return """
                {"projectCode":"%s","agentId":"%s"%s,
                 "hostname":"localhost","heartbeatSeconds":10,"loadedRules":0}
                """.formatted(PROJECT, agentId, env);
    }
}
