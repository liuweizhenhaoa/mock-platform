package com.example.mockplatform.controller;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shared/authenticated deployments must reject a tokenless agent even when the request happens to
 * come from loopback: local trust exists only in the local no-login mode.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:agentcfg-auth;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true"
})
@AutoConfigureMockMvc
class AgentSharedAuthIntegrationTest {

    private static final String PROJECT = "AGENTCFG";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private EnvironmentRepository environmentRepository;

    @BeforeEach
    void setUp() {
        Project project = new Project();
        project.setCode(PROJECT);
        project.setName("Agent Config");
        project.setCreatedAt(Instant.now());
        Long projectId = projectRepository.save(project).getId();

        Environment environment = new Environment();
        environment.setProjectId(projectId);
        environment.setCode("default");
        environment.setName("default");
        environment.setDefault(true);
        environment.setAgentToken("d".repeat(64));
        environmentRepository.save(environment);
    }

    @Test
    void tokenlessAgentHeartbeatIsRejectedOnASharedInstance() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"projectCode":"AGENTCFG","agentId":"shared-agent",
                                 "environment":"default","heartbeatSeconds":10}
                                """))
                .andExpect(status().isUnauthorized());
    }
}
