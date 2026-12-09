package com.example.mockplatform.controller;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * After the application context starts, both probes are public: liveness keeps its old contract,
 * while readiness is only UP once schema migrations and seeding/backfills completed.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:readiness;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true"
})
@AutoConfigureMockMvc
class ReadinessIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void healthRemainsLivenessAndReadyIsUpAfterSeeding() throws Exception {
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.service").value("mock-platform"));

        mockMvc.perform(get("/api/ready"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"))
                .andExpect(jsonPath("$.phase").value("ready"))
                .andExpect(jsonPath("$.readyAt").isNotEmpty());
    }
}
