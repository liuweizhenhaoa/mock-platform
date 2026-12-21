package com.example.mockplatform.controller;

import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Path aggregation shape. {@code require-token=false} keeps this class focused on the payload; the
 * access rules themselves live in {@link MockClientConfigTokenIntegrationTest} and
 * {@link MockClientConfigRequireTokenIntegrationTest}.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:mockclientcfg;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=true",
        "mock.client-config.require-token=false"
})
@AutoConfigureMockMvc
class MockClientConfigIntegrationTest {

    private static final String PROJECT = "MOCKCLIENT";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectRepository projectRepository;

    @Autowired
    private EnvironmentRepository environmentRepository;

    @Autowired
    private HttpMockRuleRepository httpMockRuleRepository;

    @Autowired
    private HttpRuleService httpRuleService;

    @Autowired
    private ProjectService projectService;

    private Project project;
    private Environment defaultEnv;
    private Environment devEnv;

    @BeforeEach
    void setUp() {
        project = projectRepository.findByCode(PROJECT).orElseGet(() -> {
            Project created = new Project();
            created.setCode(PROJECT);
            created.setName("Mock Client Config");
            created.setCreatedAt(Instant.now());
            return projectRepository.save(created);
        });
        defaultEnv = environment("default", true, false);
        devEnv = environment("dev", false, false);
        httpMockRuleRepository.deleteAll();
    }

    @Test
    void returnsEnabledUnexpiredPathsAndPatternsWithoutAuthentication() throws Exception {
        HttpRuleRequest orderGet = rule("orders-get", "/api/pay/orders", "GET", true,
                devEnv.getId(), null, true);
        HttpRuleRequest orderPost = rule("orders-post", "/api/pay/orders", "POST", true,
                devEnv.getId(), null, true);
        httpRuleService.create(project.getId(), orderGet);
        httpRuleService.create(project.getId(), orderPost);
        httpRuleService.create(project.getId(), rule("order-detail", "/api/pay/orders/{id}", "GET",
                true, devEnv.getId(), null, true));
        httpRuleService.create(project.getId(), rule("pay-any", "/api/pay/**", "GET",
                true, devEnv.getId(), null, true));
        httpRuleService.create(project.getId(), rule("disabled", "/api/pay/disabled", "GET",
                false, devEnv.getId(), null, true));
        httpRuleService.create(project.getId(), rule("expired", "/api/pay/expired", "GET",
                true, devEnv.getId(), Instant.now().minusSeconds(60), false));
        httpRuleService.create(project.getId(), rule("default-only", "/api/default-only", "GET",
                true, defaultEnv.getId(), null, true));

        // No login/session on this request: /api/mock-client/** is tokenless like /mock/**.
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.projectCode").value(PROJECT))
                .andExpect(jsonPath("$.envCode").value("dev"))
                .andExpect(jsonPath("$.paths", contains("/api/pay/orders")))
                .andExpect(jsonPath("$.patterns", contains("/api/pay/**", "/api/pay/orders/{id}")));
    }

    @Test
    void omittedEnvironmentResolvesToTheDefaultEnvironment() throws Exception {
        httpRuleService.create(project.getId(), rule("default-rule", "/api/default-only", "GET",
                true, defaultEnv.getId(), null, true));
        httpRuleService.create(project.getId(), rule("dev-rule", "/api/dev-only", "GET",
                true, devEnv.getId(), null, true));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.envCode").value("default"))
                .andExpect(jsonPath("$.paths", contains("/api/default-only")))
                .andExpect(jsonPath("$.patterns", empty()));
    }

    @Test
    void productionEnvironmentAlwaysDisablesAndHidesPaths() throws Exception {
        Environment stage = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("stage", "Stage", null, false));
        httpRuleService.create(project.getId(), rule("legacy-stage", "/api/legacy", "GET",
                true, stage.getId(), null, true));
        projectService.updateEnvironment(stage.getId(),
                new EnvironmentUpdateRequest("Stage", null, true));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "stage"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.projectCode").value(PROJECT))
                .andExpect(jsonPath("$.envCode").value("stage"))
                .andExpect(jsonPath("$.paths", empty()))
                .andExpect(jsonPath("$.patterns", empty()));
    }

    /**
     * Unknown codes answer the same 200 / enabled=false shape as a stopped environment, so this
     * readable endpoint cannot be used to enumerate which project codes exist.
     */
    @Test
    void missingParameterFailsButUnknownCodesStayNonEnumerating() throws Exception {
        mockMvc.perform(get("/api/mock-client/config"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", "UNKNOWN-PROJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.paths", empty()))
                .andExpect(jsonPath("$.patterns", empty()))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("projectCode")));
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "missing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("envCode")));
    }

    /**
     * The unknown-project and unknown-environment answers share one wording, so guessing an envCode
     * can no longer confirm that a projectCode exists while {@code require-token=false} is in use.
     */
    @Test
    void unknownProjectAndUnknownEnvironmentAnswerTheSameMessage() throws Exception {
        String unknownProject = messageFor("NO-SUCH-PROJECT", "dev");
        String unknownEnvironment = messageFor(PROJECT, "no-such-env");
        String bothUnknown = messageFor("NO-SUCH-PROJECT", "no-such-env");

        org.assertj.core.api.Assertions.assertThat(unknownEnvironment)
                .isEqualTo(unknownProject)
                .isEqualTo(bothUnknown)
                .isEqualTo(com.example.mockplatform.service.MockClientConfigService.UNKNOWN_TARGET_MESSAGE)
                .contains("projectCode")
                .contains("envCode");
    }

    /**
     * The additive {@code interfaces[].cases[]} view groups the same rules by method+path in hit order,
     * names the marker-driven Cases the browser can switch to, and flags the ones it cannot. Old clients
     * keep reading paths/patterns untouched.
     */
    @Test
    void interfacesGroupCasesByMethodAndPathInHitOrder() throws Exception {
        httpRuleService.create(project.getId(), rule("pay-default", "/api/pay", "POST", true,
                devEnv.getId(), null, true));
        httpRuleService.create(project.getId(), markerRule("pay-declined", "/api/pay", "POST", "declined", 20));
        httpRuleService.create(project.getId(), markerRule("pay-timeout", "/api/pay", "POST", "timeout", 30));
        httpRuleService.create(project.getId(), rule("orders-get", "/api/pay", "GET", true,
                devEnv.getId(), null, true));
        httpRuleService.create(project.getId(), rule("gone", "/api/pay/gone", "POST", false,
                devEnv.getId(), null, true));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                // old fields unchanged
                .andExpect(jsonPath("$.paths", contains("/api/pay")))
                .andExpect(jsonPath("$.patterns", empty()))
                // new view
                .andExpect(jsonPath("$.interfaces.length()").value(2))
                .andExpect(jsonPath("$.interfaces[0].displayName").value("POST /api/pay"))
                .andExpect(jsonPath("$.interfaces[0].cases.length()").value(3))
                .andExpect(jsonPath("$.interfaces[0].cases[0].name").value("timeout"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].switchable").value(true))
                .andExpect(jsonPath("$.interfaces[0].cases[0].fallback").value(false))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions.length()").value(0))
                .andExpect(jsonPath("$.interfaces[0].cases[2].fallback").value(true))
                .andExpect(jsonPath("$.interfaces[0].cases[2].switchable").value(false))
                .andExpect(jsonPath("$.interfaces[1].displayName").value("GET /api/pay"))
                .andExpect(jsonPath("$.interfaces[1].cases.length()").value(1));
    }

    /**
     * A Case keyed on business fields is answered by the caller's real request, not by a click, so it is
     * listed for reading only. Reporting it as switchable would let the panel promise a Case that the
     * platform then ignores.
     */
    @Test
    void businessFieldCasesAreListedButNotSwitchable() throws Exception {
        HttpRuleRequest conditional = rule("pay-risk", "/api/risk", "POST", true, devEnv.getId(), null, true);
        httpRuleService.create(project.getId(), new HttpRuleRequest(conditional.name(), conditional.path(),
                conditional.method(), null, java.util.Map.of("channel", "blue"), "NONE", null, 200,
                "application/json", "{}", null, 120, 5, true, devEnv.getId(), null, true, null, null));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.interfaces[0].cases[0].switchable").value(false))
                .andExpect(jsonPath("$.interfaces[0].cases[0].fallback").value(false))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].kind").value("query"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].field").value("channel"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].delayMs").value(120));
    }

    /** A non-ASCII rule name cannot become a header value, so it must not be advertised as a Case name. */
    @Test
    void nonAsciiRuleNamesAreNotAdvertisedAsCaseNames() throws Exception {
        httpRuleService.create(project.getId(), rule("余额不足", "/api/pay", "POST", true,
                devEnv.getId(), null, true));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.interfaces[0].cases[0].name").doesNotExist())
                .andExpect(jsonPath("$.interfaces[0].cases[0].fallback").value(true));
    }

    /** Disabled answers must keep the same shape: an empty list, never a missing field. */
    @Test
    void disabledAnswersStillCarryAnEmptyInterfaceList() throws Exception {
        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", "NO-SUCH-PROJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.interfaces", empty()));
    }

    /**
     * A rule that reads the marker without naming a Case — the legacy wildcard, an {@code equals "*"} or a
     * bare {@code exists} — is not clickable and it is not the interface's unconditional default either,
     * because a request that sends no marker never reaches it. Advertising {@code "*"} as a Case name made
     * the SDK drop the name and render an unlabelled row; claiming a fallback would promise a Case the
     * platform then ignores. The marker has to show up as the condition it is.
     */
    @Test
    void markerRulesThatNameNoCaseAreNeitherClickableNorTheDefault() throws Exception {
        httpRuleService.create(project.getId(), markerRule("legacy-wild", "/api/probe", "POST", "*", 5));
        httpRuleService.create(project.getId(), conditionRule("cond-wild", "/api/probe2",
                new com.example.mockplatform.dto.MatchCondition("HEADER", "X-Mock-Case", "equals",
                        com.fasterxml.jackson.databind.node.TextNode.valueOf("*"))));
        httpRuleService.create(project.getId(), conditionRule("cond-exists", "/api/probe3",
                new com.example.mockplatform.dto.MatchCondition("HEADER", "X-Mock-Case", "exists",
                        com.fasterxml.jackson.databind.node.NullNode.getInstance())));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.interfaces[0].cases[0].name").value("legacy-wild"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].switchable").value(false))
                .andExpect(jsonPath("$.interfaces[0].cases[0].fallback").value(false))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].kind").value("header"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].field").value("X-Mock-Case"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].operator").value("exists"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions[0].value").value("*"))
                .andExpect(jsonPath("$.interfaces[1].cases[0].switchable").value(false))
                .andExpect(jsonPath("$.interfaces[1].cases[0].fallback").value(false))
                .andExpect(jsonPath("$.interfaces[1].cases[0].conditions[0].operator").value("equals"))
                .andExpect(jsonPath("$.interfaces[2].cases[0].switchable").value(false))
                .andExpect(jsonPath("$.interfaces[2].cases[0].fallback").value(false))
                .andExpect(jsonPath("$.interfaces[2].cases[0].conditions[0].operator").value("exists"))
                .andExpect(jsonPath("$.interfaces[2].cases[0].conditions[0].value").value(""));
    }

    /** The marker a rule can be clicked for stays a clean Case: its own condition is not listed twice. */
    @Test
    void aNamedCaseDoesNotRepeatItsOwnMarkerAsACondition() throws Exception {
        httpRuleService.create(project.getId(), markerRule("pay-declined", "/api/claim", "POST", "declined", 20));
        httpRuleService.create(project.getId(), rule("pay-default", "/api/claim", "POST", true,
                devEnv.getId(), null, true));

        mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", PROJECT)
                        .param("envCode", "dev"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.interfaces[0].cases[0].name").value("declined"))
                .andExpect(jsonPath("$.interfaces[0].cases[0].switchable").value(true))
                .andExpect(jsonPath("$.interfaces[0].cases[0].conditions.length()").value(0))
                .andExpect(jsonPath("$.interfaces[0].cases[1].fallback").value(true));
    }

    private HttpRuleRequest conditionRule(String name, String path,
                                          com.example.mockplatform.dto.MatchCondition condition) {
        HttpRuleRequest base = rule(name, path, "POST", true, devEnv.getId(), null, true);
        return new HttpRuleRequest(base.name(), base.path(), base.method(), null, null, "NONE", null,
                200, "application/json", "{\"probe\":1}", null, 0, 5, true, devEnv.getId(), null,
                true, null, null, null, null, java.util.List.of(condition));
    }

    private HttpRuleRequest markerRule(String name, String path, String method, String caseName, int priority) {
        return new HttpRuleRequest(name, path, method, java.util.Map.of("X-Mock-Case", caseName), null,
                "NONE", null, 200, "application/json", "{\"case\":\"" + caseName + "\"}",
                null, 0, priority, true, devEnv.getId(), null, true, null, null);
    }

    private String messageFor(String projectCode, String envCode) throws Exception {
        String body = mockMvc.perform(get("/api/mock-client/config")
                        .param("projectCode", projectCode)
                        .param("envCode", envCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.paths", empty()))
                .andExpect(jsonPath("$.patterns", empty()))
                .andReturn().getResponse().getContentAsString(
                        java.nio.charset.StandardCharsets.UTF_8);
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).get("message").asText();
    }

    private Environment environment(String code, boolean isDefault, boolean production) {
        return environmentRepository.findByProjectIdAndCode(project.getId(), code)
                .orElseGet(() -> {
                    Environment environment = new Environment();
                    environment.setProjectId(project.getId());
                    environment.setCode(code);
                    environment.setName(code);
                    environment.setDefault(isDefault);
                    environment.setProductionExplicit(production);
                    return environmentRepository.save(environment);
                });
    }

    private static HttpRuleRequest rule(String name, String path, String method, boolean enabled,
                                        Long environmentId, Instant expiresAt, boolean permanent) {
        return new HttpRuleRequest(name, path, method, null, null, "NONE", null, 200,
                "application/json", "{}", null, 0, 0, enabled, environmentId, expiresAt,
                permanent, null, null);
    }
}
