package com.example.mockplatform.controller;

import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Authenticated deployments do not silently leave the bootstrap config world-readable: without a
 * token the request is refused with an instruction instead of answered.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mockclientreqtoken;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true"
})
@AutoConfigureMockMvc
class MockClientConfigRequireTokenIntegrationTest {

    private static final String PROJECT = "MOCKREQTOKEN";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @BeforeEach
    void setUp() {
        if (projectRepository.findByCode(PROJECT).isEmpty()) {
            Project project = new Project();
            project.setCode(PROJECT);
            project.setName("Require token");
            project.setCreatedAt(Instant.now());
            projectRepository.save(project);
        }
    }

    @Test
    void anonymousReadIsRefusedUntilAnOperatorDecides() throws Exception {
        mockMvc.perform(get("/api/mock-client/config").param("projectCode", PROJECT))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(MockClientConfigController.TOKEN_NOT_CONFIGURED_CODE))
                .andExpect(jsonPath("$.hint").value(
                        org.hamcrest.Matchers.containsString("MOCK_CLIENT_CONFIG_TOKEN")))
                .andExpect(jsonPath("$.paths").doesNotExist());
    }

    @Test
    void unknownProjectStillCannotBeToldApartFromARefusedOne() throws Exception {
        mockMvc.perform(get("/api/mock-client/config").param("projectCode", "NO-SUCH-PROJECT"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(MockClientConfigController.TOKEN_NOT_CONFIGURED_CODE));
    }
}
