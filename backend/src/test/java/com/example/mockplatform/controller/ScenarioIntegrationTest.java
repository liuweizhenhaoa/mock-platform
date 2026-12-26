package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.repository.ScenarioSessionRepository;
import com.example.mockplatform.service.ProjectService;
import com.example.mockplatform.service.ScenarioService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:scenario;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop", "mock.auth.enabled=false"})
@AutoConfigureMockMvc
class ScenarioIntegrationTest {
    @Autowired
    private MockMvc mvc;
    @Autowired
    private ProjectService projects;
    @Autowired
    private ObjectMapper mapper;
    @Autowired
    private ScenarioSessionRepository sessions;
    @Autowired
    private ScenarioService service;

    private Environment environment;
    private String root;
    private String url;
    private Long env;

    @BeforeEach
    void init() {
        var project = projects.create(new ProjectRequest("SC" + System.nanoTime(), "test", null));
        environment = projects.createEnvironment(project.getId(), new EnvironmentRequest("dev", "Dev", null, false));
        env = environment.getId();
        root = "/api/projects/" + project.getId() + "/scenarios";
        url = "/mock/" + project.getCode() + "/pay";
    }

    private String scenario(String code, int status) {
        return """
                {"code":"%s","name":"pay","rules":[{"name":"pay","method":"GET","path":"/pay",
                "environmentId":%d,"statusCode":%d,"responseBody":"ok"}]}
                """.formatted(code, env, status);
    }

    private String use(String code, String slot) throws Exception {
        var result = mvc.perform(post(root + "/session?environment=dev&slot=" + slot).header("Host", "localhost")
                        .contentType("application/json").content("""
                                {"code":"%s","seconds":120}
                                """.formatted(code)))
                .andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsByteArray()).get("token").asText();
    }

    private void probe(String token, int expected) throws Exception {
        mvc.perform(get(url).header("Host", "localhost").header("X-Mock-Env", "dev").header(ScenarioService.HEADER, token))
                .andExpect(status().is(expected));
    }

    @Test
    void independentSessionsSwitchOffAndExpireWithoutChangingOrdinaryRequests() throws Exception {
        mvc.perform(post(root + "?environment=dev").header("Host", "localhost").contentType("application/json")
                        .content("{\"scenarios\":[" + scenario("ok", 200) + "," + scenario("no", 422) + "]}"))
                .andExpect(status().isOk());
        String a = use("ok", "a");
        String b = use("no", "b");
        probe(a, 200);
        probe(b, 422);
        mvc.perform(get(url).header("Host", "localhost").header("X-Mock-Env", "dev")).andExpect(status().isNotFound());
        mvc.perform(get(url).header("Host", "localhost").header("X-Mock-Env", "dev").header(ScenarioService.HEADER, a)
                .header("Idempotency-Key", "shared")).andExpect(status().isBadRequest());
        String next = use("no", "a");
        probe(a, 403);
        probe(next, 422);
        mvc.perform(post(root + "/off?environment=dev&slot=a").header("Host", "localhost")).andExpect(status().isOk());
        probe(next, 403);
        probe(b, 422);
        var row = sessions.findByEnvironmentIdAndToken(env, b).orElseThrow();
        row.setExpiresAt(Instant.EPOCH);
        sessions.save(row);
        probe(b, 403);
    }

    @Test
    void invalidBatchRollsBack() throws Exception {
        mvc.perform(post(root + "?environment=dev").header("Host", "localhost").contentType("application/json")
                        .content("{\"scenarios\":[" + scenario("ok", 200) + ","
                                + scenario("bad", 200).replace("/pay", "/**") + "]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(root + "?environment=dev").header("Host", "localhost")).andExpect(status().isOk()).andExpect(content().json("[]"));
    }

    @Test
    void sameCodeAndSlotAreIndependentAcrossActors() throws Exception {
        try {
            var use = new ScenarioService.Activation("pay", 60);
            for (String actor : List.of("alice", "bob")) {
                SecurityContextHolder.getContext().setAuthentication(
                        UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
                assertThat(service.list(environment)).isEmpty();
                assertThat(service.current(environment, "main")).containsEntry("active", false);
                var def = mapper.readValue(scenario("pay", actor.equals("alice") ? 200 : 422),
                        ScenarioService.Definition.class);
                service.save(environment, new ScenarioService.Batch(List.of(def)), false);
                service.activate(environment, "main", use);
            }
            service.off(environment, "main");
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated("alice", null, List.of()));
            var alice = service.current(environment, "main");
            assertThat(alice).containsEntry("active", true);
            assertThat(service.resolve(environment, (String) alice.get("token")).get(0).getStatusCode()).isEqualTo(200);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
