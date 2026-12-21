package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.service.HttpRuleHitStatsService;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.HttpMockService;
import com.example.mockplatform.service.LogService;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The 24 hour aggregation against real rows: the platform writes the logs, the endpoint counts them, and
 * the numbers must line up with what a person just did. This is the half the console cannot fake — a
 * Case row that says "3 次" has to mean three requests that actually answered with that rule.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:hitstats;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleHitStatsIntegrationTest {

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService ruleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private LogService logService;
    @Autowired
    private InvocationLogRepository logRepository;
    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void aggregatesRealHitsPerRulePerInterfaceAndKeepsTheWindowAndTypeScoped() throws Exception {
        Project project = newProject("HITSTATS");
        long fallbackRule = ruleId(project, "pay-default");
        long declinedRule = ruleId(project, "pay-declined");

        // Three requests a person actually made through the mock entry, each writing its own log row.
        hit(project, "POST", "/api/pay", null);
        hit(project, "POST", "/api/pay", "declined");
        hit(project, "POST", "/api/pay", "declined");
        // Nobody matched this URL, so the miss belongs to the interface, not to any rule.
        hit(project, "GET", "/api/never-registered", null);

        JsonNode body = json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default"));

        assertThat(body.path("windowHours").asInt()).isEqualTo(HttpRuleHitStatsService.DEFAULT_WINDOW_HOURS);
        assertThat(body.path("environment").asText()).isEqualTo("default");
        assertThat(body.path("since").asText()).isNotBlank();
        assertThat(body.path("totals").path("hits").asLong()).isEqualTo(3);
        assertThat(body.path("totals").path("rulesWithHits").asInt()).isEqualTo(2);

        JsonNode declined = ruleNode(body, declinedRule);
        assertThat(declined.path("hits").asInt()).isEqualTo(2);
        assertThat(declined.path("ruleName").asText()).isEqualTo("pay-declined");
        assertThat(declined.path("endpointKey").asText()).isEqualTo("POST /api/pay");
        assertThat(declined.path("lastCaseHeader").asText()).isEqualTo("declined");
        assertThat(declined.path("lastStatus").asInt()).isEqualTo(200);
        assertThat(declined.path("lastRequestPath").asText()).isEqualTo("/api/pay");
        assertThat(declined.path("lastRequestMethod").asText()).isEqualTo("POST");
        assertThat(declined.path("lastTraceId").asText()).startsWith("tr-");
        assertThat(declined.path("lastLogId").asLong()).isPositive();
        assertThat(declined.path("lastHitAt").asText()).isNotBlank();

        JsonNode fallback = ruleNode(body, fallbackRule);
        assertThat(fallback.path("hits").asInt()).isEqualTo(1);
        // The fallback answered a request that named no Case, so the evidence must not claim one.
        assertThat(fallback.path("lastCaseHeader").isMissingNode()
                || fallback.path("lastCaseHeader").isNull()).isTrue();

        JsonNode endpoint = endpointNode(body, "POST /api/pay");
        assertThat(endpoint.path("hits").asInt()).isEqualTo(3);
        // The interface's own newest evidence is the newest rule hit, which here is a declined request.
        assertThat(endpoint.path("lastRuleId").asLong()).isEqualTo(declinedRule);
        assertThat(endpoint.path("lastRuleName").asText()).isEqualTo("pay-declined");
        assertThat(endpoint.path("lastTraceId").asText())
                .isEqualTo(declined.path("lastTraceId").asText());

        JsonNode miss = pathNode(body, "GET /api/never-registered");
        assertThat(miss.path("misses").asInt()).isEqualTo(1);
        assertThat(miss.path("reasons").path("NO_RULE").asInt()).isEqualTo(1);
        assertThat(miss.path("lastStatus").asInt()).isEqualTo(404);
        assertThat(miss.path("lastTraceId").asText()).startsWith("tr-");

        // Other environments stay out of these numbers, even in the same project.
        assertThat(json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "staging")).path("totals").path("hits").asInt()).isZero();
    }

    @Test
    void ignoresOlderRowsOtherRuleTypesAndTheOtherEnvironmentsRows() throws Exception {
        Project project = newProject("HITSCOPE");
        long declinedRule = ruleId(project, "pay-declined");
        Instant before = Instant.now().minus(30, ChronoUnit.HOURS);

        // A METHOD rule can share an id with an HTTP rule; the log type is what separates them.
        logService.record(project.getId(), "default", "METHOD", "com.acme.Pay#charge", true,
                declinedRule, "method-twin", null, null, null, null, "200 ok", 2L);
        // An unforced miss that still names a rule stays a miss, and needs the request columns to be
        // attributable to an interface.
        logService.recordDetailed(project.getId(), "default", "HTTP", "POST /api/pay", false,
                declinedRule, "pay-declined", "DELAY_INTERRUPTED", null,
                "x-mock-case: declined", null, "500 mock delay interrupted", 9L,
                "POST", "/api/pay", null, null);
        // Older than the window, and the same rule in another environment: neither may be counted.
        saveAged(project, declinedRule, "default", before);
        saveAged(project, declinedRule, "staging", Instant.now());

        JsonNode body = json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default"));

        assertThat(body.path("totals").path("hits").asLong()).isZero();
        assertThat(body.path("totals").path("rulesWithHits").asInt()).isZero();
        assertThat(body.path("totals").path("misses").asLong()).isEqualTo(1);
        assertThat(body.path("rules")).isEmpty();
        assertThat(body.path("endpoints")).isEmpty();
        JsonNode miss = pathNode(body, "POST /api/pay");
        assertThat(miss.path("misses").asInt()).isEqualTo(1);
        assertThat(miss.path("reasons").path("DELAY_INTERRUPTED").asInt()).isEqualTo(1);
        assertThat(miss.path("lastCaseHeader").asText()).isEqualTo("declined");
        assertThat(miss.path("lastStatus").asInt()).isEqualTo(500);
    }

    @Test
    void rejectsAMissingEnvironmentAnImpossibleWindowAndHidesAnUnreachableEnvironment() throws Exception {
        Project project = newProject("HITSTATS");
        mockMvc.perform(scoped(get("/api/projects/{id}/http-rules/hit-stats", project.getId())))
                .andExpect(status().isBadRequest());
        mockMvc.perform(scoped(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                        .param("environment", "default").param("hours", "0")))
                .andExpect(status().isBadRequest());
        mockMvc.perform(scoped(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                        .param("environment", "default").param("hours",
                                String.valueOf(HttpRuleHitStatsService.MAX_WINDOW_HOURS + 1))))
                .andExpect(status().isBadRequest());
        mockMvc.perform(scoped(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                        .param("environment", "nope")))
                .andExpect(status().isNotFound());
        mockMvc.perform(scoped(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                        .param("environment", "default").param("hours", "48")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.windowHours").value(48));
    }

    /** A project whose default environment plus one Case and one fallback rule the tests can hit. */
    private Project newProject(String prefix) {
        Project project = projectService.create(
                new ProjectRequest(prefix + System.nanoTime(), prefix, null));
        projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("staging", "staging", null, false));
        create(project, "pay-default", "/api/pay", "POST", null, 0);
        create(project, "pay-declined", "/api/pay", "POST", Map.of("X-Mock-Case", "declined"), 20);
        return project;
    }

    private void create(Project project, String name, String path, String method,
                        Map<String, String> matchHeaders, int priority) {
        ruleService.create(project.getId(), new HttpRuleRequest(name, path, method, matchHeaders, null,
                "NONE", null, 200, "application/json", "{\"source\":\"" + name + "\"}",
                null, 0, priority, true, null, null, true, null, null));
    }

    private long ruleId(Project project, String name) {
        return ruleService.list(project.getId(), "default").stream()
                .filter(rule -> name.equals(rule.getName()))
                .map(rule -> rule.getId())
                .findFirst().orElseThrow();
    }

    private void hit(Project project, String method, String path, String selectedCase) {
        MockHttpServletRequest request = new MockHttpServletRequest(method,
                "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        if (selectedCase != null) {
            request.addHeader("X-Mock-Case", selectedCase);
        }
        request.setContentType("application/json");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));
        httpMockService.handle(project.getCode(), request);
    }

    private void saveAged(Project project, Long ruleId, String environment, Instant createdAt) {
        InvocationLog entry = new InvocationLog();
        entry.setProjectId(project.getId());
        entry.setType("HTTP");
        entry.setEnvironment(environment);
        entry.setTarget("POST /api/pay");
        entry.setMatched(true);
        entry.setRuleId(ruleId);
        entry.setRuleName("pay-declined");
        entry.setHttpMethod("POST");
        entry.setRequestPath("/api/pay");
        entry.setDurationMs(1);
        entry.setCreatedAt(createdAt);
        logRepository.save(entry);
        logRepository.flush();
    }

    private JsonNode json(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder)
            throws Exception {
        MvcResult result = mockMvc.perform(scoped(builder)).andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** The local loopback headers the log/read guards expect in this deployment. */
    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder scoped(
            org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder builder) {
        return builder.with(request -> {
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("Host", "127.0.0.1");
            return request;
        });
    }

    private JsonNode ruleNode(JsonNode body, long ruleId) {
        return find(body.path("rules"), "ruleId", ruleId);
    }

    private JsonNode endpointNode(JsonNode body, String key) {
        return find(body.path("endpoints"), "key", key);
    }

    private JsonNode pathNode(JsonNode body, String methodPath) {
        String[] parts = methodPath.split(" ", 2);
        for (JsonNode node : body.path("paths")) {
            if (parts[0].equals(node.path("method").asText())
                    && parts[1].equals(node.path("path").asText())) {
                return node;
            }
        }
        throw new AssertionError("no path row for " + methodPath + " in " + body.path("paths"));
    }

    private JsonNode find(JsonNode nodes, String field, Object wanted) {
        for (JsonNode node : nodes) {
            boolean same = wanted instanceof String
                    ? wanted.equals(node.path(field).asText())
                    : node.path(field).asLong() == ((Number) wanted).longValue();
            if (same) {
                return node;
            }
        }
        throw new AssertionError("no row with " + field + "=" + wanted + " in " + nodes);
    }
}
