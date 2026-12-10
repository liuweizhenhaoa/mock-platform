package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.security.AuditSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Environment rows carry the same createdBy/updatedBy audit pair as projects, so the
 * "recently modified" column shows the operator that made the change instead of the owner.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:envaudit;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class EnvironmentAuditTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void environmentStampsAndExposesBothAuditActors() throws Exception {
        Project project = project("ENVAUDIT");
        Environment environment = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("audit", "审计", null, false));

        assertThat(environment.getCreatedBy()).isEqualTo(AuditSupport.LOCAL_ACTOR);
        assertThat(environment.getUpdatedBy()).isEqualTo(AuditSupport.LOCAL_ACTOR);

        mockMvc.perform(put("/api/environments/" + environment.getId())
                        .contentType("application/json")
                        .content("{\"name\":\"审计环境\"}")
                        .with(loopback()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.createdBy").value(AuditSupport.LOCAL_ACTOR))
                .andExpect(jsonPath("$.updatedBy").value(AuditSupport.LOCAL_ACTOR))
                .andExpect(jsonPath("$.name").value("审计环境"));
    }

    private static RequestPostProcessor loopback() {
        return request -> {
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("Host", "127.0.0.1");
            return request;
        };
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix, null), "tester");
    }
}
