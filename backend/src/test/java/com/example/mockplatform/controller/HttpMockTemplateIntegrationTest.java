package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Request-aware response templates must use the real method/path/query/header/body and captured
 * path variables without changing the existing random/now/seq tokens.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:http-template;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpMockTemplateIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService ruleService;

    @Test
    void resolvesRequestMethodPathQueryHeaderAndPathVariables() throws Exception {
        Project project = project("TPL");
        Environment dev = environment(project, "dev");
        ruleService.create(project.getId(), new com.example.mockplatform.dto.HttpRuleRequest(
                "template", "/users/{id}", "GET", null, null, "NONE", null,
                200, "application/json",
                "{\"id\":\"{{request.pathvar.id}}\",\"tag\":\"{{request.query.tag}}\","
                        + "\"who\":\"{{request.header.X-Demo}}\",\"path\":\"{{request.path}}\","
                        + "\"method\":\"{{request.method}}\"}",
                null, 0, 0, true, dev.getId(), null, true, null, null), false, null);

        mockMvc.perform(get("/mock/" + project.getCode() + "/users/42?tag=mock")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Demo", "alice"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"id":"42","tag":"mock","who":"alice","path":"/users/42","method":"GET"}
                        """));
    }

    @Test
    void exposesRequestBodyAndEmptyValuesForMissingFields() throws Exception {
        Project project = project("TPLBODY");
        Environment dev = environment(project, "dev");
        ruleService.create(project.getId(), new com.example.mockplatform.dto.HttpRuleRequest(
                "body echo", "/echo", "POST", null, null, "NONE", null,
                200, "application/json",
                "{\"body\":{{request.body}},\"missing\":\"{{request.query.none}}\"}",
                null, 0, 0, true, dev.getId(), null, true, null, null), false, null);

        mockMvc.perform(post("/mock/" + project.getCode() + "/echo")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .contentType("application/json")
                        .content("{\"name\":\"Ada\"}"))
                .andExpect(status().isOk())
                .andExpect(content().json("""
                        {"body":{"name":"Ada"},"missing":""}
                        """));
    }

    private Project project(String prefix) {
        return projectService.create(new ProjectRequest(prefix + System.nanoTime(), prefix, null));
    }

    private Environment environment(Project project, String code) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, false));
    }
}
