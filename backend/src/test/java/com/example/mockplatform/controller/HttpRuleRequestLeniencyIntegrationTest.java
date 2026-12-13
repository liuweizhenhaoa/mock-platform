package com.example.mockplatform.controller;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end contract for HTTP rule request maps: the management API accepts objects and string
 * JSON, stores both, returns a readable 400 for malformed strings (never a 500), and the saved
 * rule still matches at {@code /mock/**}.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:httpruleniency;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleRequestLeniencyIntegrationTest {

    private static final String PROJECT_CODE = "LENHDR";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private EnvironmentRepository environmentRepository;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private Long projectId;
    private Long environmentId;

    @BeforeEach
    void setUp() {
        Project project = projectRepository.findByCode(PROJECT_CODE).orElseGet(() -> {
            Project created = new Project();
            created.setCode(PROJECT_CODE);
            created.setName("Lenient header rules");
            created.setOwner("local");
            created.setCreatedAt(Instant.now());
            return projectRepository.save(created);
        });
        projectId = project.getId();

        Environment environment = environmentRepository
                .findByProjectIdAndCode(projectId, "default")
                .orElseGet(() -> {
                    Environment created = new Environment();
                    created.setProjectId(projectId);
                    created.setCode("default");
                    created.setName("默认环境");
                    created.setOwner("local");
                    created.setDefault(true);
                    return environmentRepository.save(created);
                });
        environmentId = environment.getId();
    }

    @Test
    void stringJsonMapsAreAcceptedAndTheRuleStillMatches() throws Exception {
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("string-rule", "/pay-string",
                                "\"{\\\"X-Mock-Scenario\\\":\\\"pay-timeout\\\"}\"",
                                "\"{\\\"X-Mock-Tag\\\":[\\\"a\\\",\\\"b\\\"]}\"")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.matchHeaders").value("{\"X-Mock-Scenario\":\"pay-timeout\"}"));

        mockMvc.perform(post("/mock/{code}/pay-string", PROJECT_CODE)
                        .header("Host", "127.0.0.1")
                        .header("X-Mock-Env", "default")
                        .header("X-Mock-Scenario", "pay-timeout"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Result", "HIT"));
    }

    @Test
    void objectMapsAreAccepted() throws Exception {
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("object-rule", "/pay-object",
                                "{\"X-Mock-Scenario\":\"pay-object\"}",
                                "{\"X-Mock-Tag\":[\"a\"]}")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.matchHeaders").value("{\"X-Mock-Scenario\":\"pay-object\"}"));
    }

    @Test
    void updateAcceptsStringJsonMaps() throws Exception {
        MvcResult created = mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("update-rule", "/pay-update", "null", "null")))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode saved = objectMapper.readTree(created.getResponse().getContentAsString());
        long ruleId = saved.get("id").asLong();

        mockMvc.perform(put("/api/http-rules/{ruleId}", ruleId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("update-rule", "/pay-update",
                                "\"{\\\"X-Mock-Scenario\\\":\\\"pay-timeout\\\"}\"", "null")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matchHeaders").value("{\"X-Mock-Scenario\":\"pay-timeout\"}"));

        mockMvc.perform(post("/mock/{code}/pay-update", PROJECT_CODE)
                        .header("Host", "127.0.0.1")
                        .header("X-Mock-Env", "default")
                        .header("X-Mock-Scenario", "pay-timeout"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Result", "HIT"));
    }

    @Test
    void malformedStringIsABadRequestWithTheFieldName() throws Exception {
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("broken-rule", "/pay-broken", "\"not-json\"", "null")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("matchHeaders"),
                                org.hamcrest.Matchers.containsString("不是合法的 JSON 对象"))));
    }

    @Test
    void nullMapsAreAccepted() throws Exception {
        mockMvc.perform(post("/api/projects/{id}/http-rules", projectId)
                        .header("Host", "127.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("null-rule", "/pay-null", "null", "null")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.matchHeaders").doesNotExist());
    }

    private String payload(String name, String path, String matchHeaders, String responseHeaders) {
        return """
                {"name":"%s","path":"%s","method":"POST","environmentId":%d,
                 "matchHeaders":%s,"matchQuery":null,"statusCode":200,"permanent":true,
                 "responseHeaders":%s}
                """.formatted(name, path, environmentId, matchHeaders, responseHeaders);
    }
}
