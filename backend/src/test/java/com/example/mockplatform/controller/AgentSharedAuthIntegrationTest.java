package com.example.mockplatform.controller;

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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shared/authenticated deployments keep login for the management UI, but agent registration stays
 * configuration based: a tokenless heartbeat is accepted and stored in its declared environment.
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

        environmentRepository.findByProjectIdAndCode(projectId, "default").orElseGet(() -> {
            Environment environment = new Environment();
            environment.setProjectId(projectId);
            environment.setCode("default");
            environment.setName("default");
            environment.setDefault(true);
            return environmentRepository.save(environment);
        });
        environmentRepository.findByProjectIdAndCode(projectId, "dev").orElseGet(() -> {
            Environment environment = new Environment();
            environment.setProjectId(projectId);
            environment.setCode("dev");
            environment.setName("dev");
            environment.setDefault(false);
            return environmentRepository.save(environment);
        });
    }

    @Test
    void tokenlessAgentHeartbeatIsAcceptedOnASharedInstance() throws Exception {
        mockMvc.perform(post("/api/agent/heartbeat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"projectCode":"AGENTCFG","agentId":"shared-agent",
                                 "environment":"dev","heartbeatSeconds":10}
                                """))
                .andExpect(status().isAccepted());

        assertThat(agentStatusRepository.findByProjectIdAndAgentId(projectId, "shared-agent")
                .orElseThrow().getEnvironment()).isEqualTo("dev");
    }
}
