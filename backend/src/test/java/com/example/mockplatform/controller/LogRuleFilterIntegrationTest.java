package com.example.mockplatform.controller;

import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.LogService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rule id and path filters are additive. Requests that only use the old parameters must keep
 * their previous behaviour, including the existing page envelope.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:log-rule-filter;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "MOCK_INSTANCE_ID=node-filter"
})
@AutoConfigureMockMvc
class LogRuleFilterIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private LogService logService;

    @Test
    void filtersByRuleIdAndPathWithoutBreakingTheOldQuery() throws Exception {
        Project demo = projectRepository.findByCode("DEMO").orElseThrow();
        String traceId = logService.recordDetailed(demo.getId(), null, "HTTP", "GET /api/users/1",
                true, 42L, "用户详情", null, null, null, null, null, 3L,
                "GET", "/api/users/1", "active=true", null);

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .param("ruleId", "42")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            request.addHeader("Host", "127.0.0.1");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].ruleId").value(42));

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .param("path", "USERS")
                        .with(request -> {
                            request.setRemoteAddr("127.0.0.1");
                            request.addHeader("Host", "127.0.0.1");
                            return request;
                        }))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1));

        mockMvc.perform(get("/api/projects/{id}/logs", demo.getId())
                        .param("type", "HTTP")
                        .param("traceId", traceId)
                        .param("ruleId", "43")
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
                        .param("path", "/not-there")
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
