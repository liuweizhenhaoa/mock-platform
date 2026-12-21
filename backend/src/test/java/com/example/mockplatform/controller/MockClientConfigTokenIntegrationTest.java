package com.example.mockplatform.controller;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.HttpRuleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * With a read-only token configured, the frontend bootstrap config requires it and answers with a
 * code that says so. The Vite plugin sends the header server-side, so the browser never sees it.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mockclienttoken;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true",
        "mock.client-config.token=read-only-dev-token"
})
@AutoConfigureMockMvc
class MockClientConfigTokenIntegrationTest {

    private static final String PROJECT = "MOCKTOKEN";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private HttpMockRuleRepository httpMockRuleRepository;

    @Autowired
    private HttpRuleService httpRuleService;

    @BeforeEach
    void setUp() {
        Project project = projectRepository.findByCode(PROJECT).orElseGet(() -> {
            Project created = new Project();
            created.setCode(PROJECT);
            created.setName("Mock client token");
            created.setCreatedAt(Instant.now());
            return projectRepository.save(created);
        });
        httpMockRuleRepository.deleteAll();
        httpRuleService.create(project.getId(), new HttpRuleRequest("order", "/api/pay/orders", "GET",
                null, null, "NONE", null, 200, "application/json", "{}", null, 0, 0, true,
                null, null, true, null, null));
    }

    @Test
    void anonymousRequestWithoutTokenIsRejectedWithACode() throws Exception {
        mockMvc.perform(get("/api/mock-client/config").param("projectCode", PROJECT))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(MockClientConfigController.INVALID_TOKEN_CODE))
                .andExpect(jsonPath("$.hint").value(org.hamcrest.Matchers.containsString("configToken")));
    }

    @Test
    void wrongTokenIsRejectedAndDoesNotLeakPaths() throws Exception {
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .header(MockClientConfigController.TOKEN_HEADER, "guess"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.paths").doesNotExist());
    }

    @Test
    void matchingTokenServesThePathWhitelist() throws Exception {
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .header(MockClientConfigController.TOKEN_HEADER, "read-only-dev-token"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.paths", contains("/api/pay/orders")));
    }
}
