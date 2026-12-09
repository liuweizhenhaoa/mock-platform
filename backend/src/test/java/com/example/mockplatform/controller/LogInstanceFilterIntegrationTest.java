package com.example.mockplatform.controller;

import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.LogService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Invocation logs now carry the serving node. The column is nullable and the filter is additive:
 * requests without {@code instanceId} keep the previous behaviour.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:log-instance;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "MOCK_INSTANCE_ID=node-test"
})
@AutoConfigureMockMvc
class LogInstanceFilterIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private LogService logService;

    @Test
    void recordsServingNodeAndFiltersWithoutBreakingOldQueries() throws Exception {
        Project demo = projectRepository.findByCode("DEMO").orElseThrow();
        String traceId = logService.record(demo.getId(), "HTTP", "GET /instance-attribution",
                true, null, null, null, null, null, null, null, 3L);

        InvocationLog saved = logService.query(demo.getId(), "HTTP", true, null, traceId, 0, 20)
                .getContent().get(0);
        assertThat(saved.getInstanceId()).isEqualTo("node-test");
        assertThat(logService.getInstanceId()).isEqualTo("node-test");

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .param("instanceId", "node-test")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            request.addHeader("Host", "127.0.0.1");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].instanceId").value("node-test"));

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .param("instanceId", "another-node")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            request.addHeader("Host", "127.0.0.1");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            request.addHeader("Host", "127.0.0.1");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));
    }
}
