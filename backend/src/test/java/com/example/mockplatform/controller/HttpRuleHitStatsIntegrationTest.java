package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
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
import java.util.ArrayList;
import java.util.List;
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
        // A Case nobody defined: the fallback answers, and the aggregation has to say so out loud.
        hit(project, "POST", "/api/pay", "nope-xyz");

        JsonNode body = json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default"));

        assertThat(body.path("windowHours").asInt()).isEqualTo(HttpRuleHitStatsService.DEFAULT_WINDOW_HOURS);
        assertThat(body.path("environment").asText()).isEqualTo("default");
        assertThat(body.path("since").asText()).isNotBlank();
        assertThat(body.path("totals").path("hits").asLong()).isEqualTo(4);
        assertThat(body.path("totals").path("rulesWithHits").asInt()).isEqualTo(2);

        JsonNode declined = ruleNode(body, declinedRule);
        assertThat(declined.path("hits").asInt()).isEqualTo(2);
        assertThat(declined.path("ruleName").asText()).isEqualTo("pay-declined");
        assertThat(declined.path("endpointKey").asText()).isEqualTo("POST /api/pay");
        assertThat(declined.path("lastCaseHeader").asText()).isEqualTo("declined");
        // The rule that answered is the rule the marker named, so the console may show a plain hit.
        assertThat(declined.path("lastCaseName").asText()).isEqualTo("declined");
        assertThat(declined.path("lastCaseClaimed").asBoolean()).isTrue();
        assertThat(declined.path("lastStatus").asInt()).isEqualTo(200);
        assertThat(declined.path("lastRequestPath").asText()).isEqualTo("/api/pay");
        assertThat(declined.path("lastRequestMethod").asText()).isEqualTo("POST");
        assertThat(declined.path("lastTraceId").asText()).startsWith("tr-");
        assertThat(declined.path("lastLogId").asLong()).isPositive();
        assertThat(declined.path("lastHitAt").asText()).isNotBlank();

        JsonNode fallback = ruleNode(body, fallbackRule);
        assertThat(fallback.path("hits").asInt()).isEqualTo(2);
        // The newest thing the fallback answered was a request naming a Case that does not exist. That is
        // the miss-shaped lie the console used to be unable to tell: the backend says it, not the UI.
        assertThat(fallback.path("lastCaseHeader").asText()).isEqualTo("nope-xyz");
        assertThat(fallback.path("lastCaseName").isMissingNode()
                || fallback.path("lastCaseName").isNull()).isTrue();
        assertThat(fallback.path("lastCaseClaimed").asBoolean()).isFalse();

        JsonNode endpoint = endpointNode(body, "POST /api/pay");
        assertThat(endpoint.path("hits").asInt()).isEqualTo(4);
        // The interface's own newest evidence is the newest rule hit, which here is the fallback taking
        // a Case nobody owns.
        assertThat(endpoint.path("lastRuleId").asLong()).isEqualTo(fallbackRule);
        assertThat(endpoint.path("lastRuleName").asText()).isEqualTo("pay-default");
        assertThat(endpoint.path("lastCaseClaimed").asBoolean()).isFalse();
        assertThat(endpoint.path("lastTraceId").asText())
                .isEqualTo(fallback.path("lastTraceId").asText());

        JsonNode miss = pathNode(body, "GET /api/never-registered");
        assertThat(miss.path("misses").asInt()).isEqualTo(1);
        assertThat(miss.path("reasons").path("NO_RULE").asInt()).isEqualTo(1);
        assertThat(miss.path("lastStatus").asInt()).isEqualTo(404);
        assertThat(miss.path("lastTraceId").asText()).startsWith("tr-");
        // Nothing answered, so no rule owns the verdict and the aggregation does not invent one.
        assertThat(miss.path("lastCaseClaimed").isMissingNode()
                || miss.path("lastCaseClaimed").isNull()).isTrue();

        // Other environments stay out of these numbers, even in the same project.
        assertThat(json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "staging")).path("totals").path("hits").asInt()).isZero();
    }

    /**
     * Whether a marker was claimed is the answering rule's own test on the value, not a comparison of two
     * names. The legacy header matcher lets any marker that <em>contains</em> its value through, so such a
     * hit is the named Case answering; a structured {@code equals} stays strict and lets the fallback take
     * the request; a rule that only requires the header to exist owns no Case at all.
     */
    @Test
    void claimsByTheMarkerTestTheAnsweringRulePutOnTheRequest() throws Exception {
        Project project = newProject("HITCLAIM");
        long declinedRule = ruleId(project, "pay-declined");
        create(project, "strict-default", "/api/strict", "POST", null, 0);
        long strictFallback = ruleId(project, "strict-default");
        conditionRule(project, "strict-timeout", "/api/strict",
                new MatchCondition("HEADER", "X-Mock-Case", "equals",
                        objectMapper.getNodeFactory().textNode("timeout")), 20);
        long strictRule = ruleId(project, "strict-timeout");
        create(project, "any-marker", "/api/any", "GET", Map.of("X-Mock-Case", "*"), 5);
        long anyRule = ruleId(project, "any-marker");

        // The marker only contains the legacy value, and that is exactly what let the request through.
        hit(project, "POST", "/api/pay", "my-declined-2");
        // The same shape against an equals condition is not that Case, so the fallback answers instead.
        hit(project, "POST", "/api/strict", "my-timeout-2");
        // An existence read names no Case, so nothing was claimed even though this rule answered.
        hit(project, "GET", "/api/any", "whatever");

        JsonNode body = json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default"));

        JsonNode declined = ruleNode(body, declinedRule);
        assertThat(declined.path("lastCaseHeader").asText()).isEqualTo("my-declined-2");
        assertThat(declined.path("lastCaseName").asText()).isEqualTo("declined");
        assertThat(declined.path("lastCaseClaimed").asBoolean()).isTrue();

        assertThat(rows(body.path("rules"))).extracting(node -> node.path("ruleId").asLong())
                .as("the strict equals rule never saw this request")
                .doesNotContain(strictRule);
        JsonNode strict = ruleNode(body, strictFallback);
        assertThat(strict.path("lastCaseHeader").asText()).isEqualTo("my-timeout-2");
        assertThat(strict.path("lastCaseName").isMissingNode()
                || strict.path("lastCaseName").isNull()).isTrue();
        assertThat(strict.path("lastCaseClaimed").asBoolean()).isFalse();

        JsonNode wildcard = ruleNode(body, anyRule);
        assertThat(wildcard.path("lastCaseHeader").asText()).isEqualTo("whatever");
        assertThat(wildcard.path("lastCaseName").isMissingNode()
                || wildcard.path("lastCaseName").isNull()).isTrue();
        assertThat(wildcard.path("lastCaseClaimed").asBoolean()).isFalse();
    }

    @Test
    void totalsCoverExistingRulesOnlyAndReportDeletedRuleHitsSeparately() throws Exception {
        Project project = newProject("HITORPHAN");
        long declinedRule = ruleId(project, "pay-declined");

        hit(project, "POST", "/api/pay", null);
        hit(project, "POST", "/api/pay", "declined");
        hit(project, "POST", "/api/pay", "declined");
        assertThat(json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default")).path("totals").path("hits").asLong()).isEqualTo(3);

        // Deleting a Case takes its card away, but its log rows stay until retention prunes them.
        ruleService.delete(declinedRule);

        JsonNode body = json(get("/api/projects/{id}/http-rules/hit-stats", project.getId())
                .param("environment", "default"));
        JsonNode totals = body.path("totals");

        // The bar adds up to the cards: one surviving rule with one hit, not the three that happened.
        assertThat(totals.path("hits").asLong()).isEqualTo(1);
        assertThat(totals.path("rulesWithHits").asInt()).isEqualTo(1);
        assertThat(totals.path("orphanRules").asInt()).isEqualTo(1);
        assertThat(totals.path("orphanHits").asLong()).isEqualTo(2);
        assertThat(rows(body.path("rules"))).extracting(node -> node.path("ruleId").asLong())
                .doesNotContain(declinedRule);
        assertThat(endpointNode(body, "POST /api/pay").path("hits").asLong()).isEqualTo(1);
        // Summing the visible cards must equal the headline, which is the whole point of the split.
        long cards = 0;
        for (JsonNode endpoint : body.path("endpoints")) {
            cards += endpoint.path("hits").asLong();
        }
        assertThat(cards).isEqualTo(totals.path("hits").asLong());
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

    /** A Case rule expressed with the new-style conditions rather than legacy matchHeaders. */
    private void conditionRule(Project project, String name, String path,
                               MatchCondition condition, int priority) {
        ruleService.create(project.getId(), new HttpRuleRequest(name, path, "POST", null, null,
                "NONE", null, 200, "application/json", "{\"source\":\"" + name + "\"}",
                null, 0, priority, true, null, null, true, null, null, null, null,
                List.of(condition)));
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

    /** The rows of an array node, for assertions that are about the set rather than one entry. */
    private static List<JsonNode> rows(JsonNode array) {
        List<JsonNode> nodes = new ArrayList<>();
        array.forEach(nodes::add);
        return nodes;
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
