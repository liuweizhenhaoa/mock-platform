package com.example.mockplatform.controller;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.dto.BatchConditionsRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.service.HttpRuleBatchService;
import com.example.mockplatform.service.HttpRuleService;
import com.example.mockplatform.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * HTTP integration coverage for the batch Mock wizard: preview, atomic batch create, atomic
 * batch condition/response updates, root catch-all refusal, production refusal, idempotency
 * replay and real {@code /mock} hits.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:batch-mock;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class HttpRuleBatchIntegrationTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_BODY = "{\"code\":0,\"message\":\"ok\",\"data\":{}}";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService ruleService;
    @Autowired
    private HttpRuleBatchService batchService;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void previewPrefixCreateIdempotencyReplayAndMockHit() throws Exception {
        Project project = project("BATCHPREFIX");
        Environment dev = environment(project, "dev", false);

        String previewBody = """
                {"environmentId": %d, "method": "any",
                 "range": {"type": "prefix", "pathPrefix": "/api/pay/"},
                 "priority": 0, "enabled": true, "permanent": true}
                """.formatted(dev.getId());
        JsonNode preview = postJson(project.getId(), "/batch/preview", previewBody, 200);
        assertThat(preview.get("count").asInt()).isEqualTo(1);
        assertThat(preview.get("environmentCode").asText()).isEqualTo("dev");
        JsonNode rule = preview.get("rules").get(0);
        assertThat(rule.get("path").asText()).isEqualTo("/api/pay/**");
        assertThat(rule.get("method").asText()).isEqualTo("ANY");
        assertThat(rule.get("name").asText()).isEqualTo("/api/pay 前缀 Mock");
        assertThat(rule.get("statusCode").asInt()).isEqualTo(200);
        assertThat(rule.get("responseBody").asText()).isEqualTo(DEFAULT_BODY);
        assertThat(rule.get("permanent").asBoolean()).isTrue();
        assertThat(rule.path("expiresAt").isMissingNode() || rule.get("expiresAt").isNull()).isTrue();
        assertThat(preview.get("conflicts")).isEmpty();
        assertThat(preview.get("overlaps")).isEmpty();

        String createBody = JSON.writeValueAsString(Map.of(
                "rules", preview.get("rules"), "idempotencyKey", "idem-prefix-1"));
        JsonNode created = postJson(project.getId(), "/batch", createBody, 201);
        assertThat(created.get("count").asInt()).isEqualTo(1);
        assertThat(created.get("replayed").asBoolean()).isFalse();
        assertThat(created.get("created").get(0).get("path").asText()).isEqualTo("/api/pay/**");
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId())).hasSize(1);

        // Same key + same body replays the stored result without creating another rule.
        JsonNode replayed = postJson(project.getId(), "/batch", createBody, 201);
        assertThat(replayed.get("replayed").asBoolean()).isTrue();
        assertThat(replayed.get("created").get(0).get("id").asLong())
                .isEqualTo(created.get("created").get(0).get("id").asLong());
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId())).hasSize(1);

        // Reusing the key for a different payload is rejected.
        String changedBody = createBody.replace("/api/pay 前缀 Mock", "另一个名字");
        postJson(project.getId(), "/batch", changedBody, 400);

        // Real /mock hit and NO_RULE miss + explicit env header requirement.
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/pay/orders/1")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Mock-Result", "HIT"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string(DEFAULT_BODY));
        MvcResult miss = mockMvc.perform(get("/mock/" + project.getCode() + "/orders/1")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(miss.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("NO_RULE");
        MvcResult noEnv = mockMvc.perform(get("/mock/" + project.getCode() + "/api/pay/orders/1")
                        .header("Host", "localhost"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(noEnv.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("MISSING_ENV");

        // A second preview of the same prefix reports the existing rule as an overlap.
        JsonNode secondPreview = postJson(project.getId(), "/batch/preview", previewBody, 200);
        assertThat(secondPreview.get("overlaps")).hasSize(1);
        assertThat(secondPreview.get("conflicts")).hasSize(1);
        assertThat(secondPreview.get("conflicts").get(0).get("reason").asText()).isEqualTo("existing");
    }

    @Test
    void previewInterfacesDedupesConditionsAndDraftOrConditionedRulesMissWithoutHeaders() throws Exception {
        Project project = project("BATCHIF");
        Environment dev = environment(project, "dev", false);

        String previewBody = """
                {"environmentId": %d, "method": "POST",
                 "range": {"type": "interfaces", "interfaces": [
                   {"method": "GET", "path": "/api/orders/{id}", "statusCode": 200,
                    "responseBody": "{\\"ok\\":true}"},
                   {"method": "get", "path": "/api/orders/{id}", "responseBody": "{\\"dup\\":true}"},
                   {"method": "POST", "path": "/api/refund", "responseBody": "{\\"refunded\\":true}"}
                 ]},
                 "conditions": [{"source": "HEADER", "field": "X-Mock-Case",
                                 "operator": "equals", "value": "v1"}],
                 "priority": 10, "enabled": false, "permanent": true}
                """.formatted(dev.getId());
        JsonNode preview = postJson(project.getId(), "/batch/preview", previewBody, 200);
        assertThat(preview.get("count").asInt()).isEqualTo(2);
        assertThat(preview.get("warnings").toString()).contains("已按 方法+路径 去重 1 个重复接口");
        JsonNode first = preview.get("rules").get(0);
        assertThat(first.get("method").asText()).isEqualTo("GET");
        assertThat(first.get("path").asText()).isEqualTo("/api/orders/{id}");
        assertThat(first.get("name").asText()).isEqualTo("orders Mock");
        assertThat(first.get("matchConditions")).hasSize(1);
        assertThat(preview.get("rules").get(1).get("method").asText()).isEqualTo("POST");
        assertThat(preview.get("rules").get(1).get("path").asText()).isEqualTo("/api/refund");

        // Draft batch (enabled=false) never responds.
        postJson(project.getId(), "/batch", JSON.writeValueAsString(Map.of(
                "rules", preview.get("rules"), "idempotencyKey", "idem-if-draft")), 201);
        List<HttpMockRule> draftRules =
                ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId());
        assertThat(draftRules).hasSize(2);
        assertThat(draftRules).allSatisfy(r -> assertThat(r.isEnabled()).isFalse());
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/orders/9")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isNotFound());

        // Enabled batch with unified header condition: missing header => 404 NO_RULE, matching => hit.
        String enabledBody = previewBody.replace("\"enabled\": false", "\"enabled\": true");
        JsonNode enabledPreview = postJson(project.getId(), "/batch/preview", enabledBody, 200);
        assertThat(enabledPreview.get("conflicts")).hasSize(2);
        // force=true confirms creating the same rules again as enabled copies.
        postJson(project.getId(), "/batch?force=true", JSON.writeValueAsString(Map.of(
                "rules", enabledPreview.get("rules"), "idempotencyKey", "idem-if-enabled")), 201);

        MvcResult noHeader = mockMvc.perform(get("/mock/" + project.getCode() + "/api/orders/9")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(noHeader.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .contains("\"matched\":false")
                .contains("CONDITIONS_MISMATCH");
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/orders/9")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"ok\":true}"));
        mockMvc.perform(post("/mock/" + project.getCode() + "/api/refund")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"refunded\":true}"));
    }

    @Test
    void rootCatchAllAndInvalidPrefixesAreRejectedEverywhere() throws Exception {
        Project project = project("BATCHROOT");
        Environment dev = environment(project, "dev", false);
        for (String bad : List.of("/**", "/*", "/{id}", "/")) {
            String previewBody = """
                    {"environmentId": %d, "range": {"type": "prefix", "pathPrefix": "%s"}}
                    """.formatted(dev.getId(), bad);
            JsonNode error = postJson(project.getId(), "/batch/preview", previewBody, 400);
            assertThat(error.get("message").asText())
                    .contains("不支持根级通配")
                    .contains("/api/**");
        }
        // Single-rule validation also refuses root catch-all paths.
        assertThatThrownBy(() -> ruleService.create(project.getId(),
                rule("root", "/**", "GET", dev.getId(), null, 200, "{}", null, 0, true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持根级通配");

        // Prefix with query/hash or placeholder segments is rejected.
        postJson(project.getId(), "/batch/preview",
                """
                {"environmentId": %d, "range": {"type": "prefix", "pathPrefix": "/api?x=1"}}
                """.formatted(dev.getId()), 400);
        postJson(project.getId(), "/batch/preview",
                """
                {"environmentId": %d, "range": {"type": "prefix", "pathPrefix": "/api/{id}"}}
                """.formatted(dev.getId()), 400);

        // Single-segment prefix is allowed but warns that it is broad.
        JsonNode broad = postJson(project.getId(), "/batch/preview",
                """
                {"environmentId": %d, "range": {"type": "prefix", "pathPrefix": "/api"}}
                """.formatted(dev.getId()), 200);
        assertThat(broad.get("warnings").toString()).contains("比较宽");
        assertThat(broad.get("rules").get(0).get("path").asText()).isEqualTo("/api/**");

        // Batch create containing a root catch-all rule is rejected and stores nothing.
        String body = JSON.writeValueAsString(Map.of("rules", List.of(
                rule("bad root", "/**", "GET", dev.getId(), null, 200, "{}", null, 0, true))));
        postJson(project.getId(), "/batch", body, 400);
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId())).isEmpty();

        // Conditions only allow HEADER / QUERY / BODY (no source IP / host matching).
        postJson(project.getId(), "/batch/preview",
                """
                {"environmentId": %d,
                 "range": {"type": "prefix", "pathPrefix": "/api/pay"},
                 "conditions": [{"source": "IP", "field": "1.2.3.4", "operator": "equals", "value": "x"}]}
                """.formatted(dev.getId()), 400);
    }

    @Test
    void productionRejectsPreviewCreateAndBatchUpdates() throws Exception {
        Project project = project("BATCHPROD");
        Environment prod = environment(project, "prod", true);
        Environment dev = environment(project, "dev", false);

        JsonNode previewError = postJson(project.getId(), "/batch/preview",
                """
                {"environmentId": %d, "range": {"type": "prefix", "pathPrefix": "/api/pay"}}
                """.formatted(prod.getId()), 400);
        assertThat(previewError.get("message").asText()).contains("生产环境禁止");

        HttpRuleRequest prodRule = rule("prod root", "/api/pay/**", "ANY", prod.getId(),
                null, 200, "{}", null, 0, false);
        postJson(project.getId(), "/batch", JSON.writeValueAsString(Map.of(
                "rules", List.of(prodRule))), 400);
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId())).isEmpty();

        HttpMockRule devRule = ruleService.create(project.getId(),
                rule("dev rule", "/api/dev", "GET", dev.getId(), null, 200, "{\"ok\":true}", null, 0, true));
        // Turn the environment into production after the rule exists.
        projectService.updateEnvironment(dev.getId(),
                new EnvironmentUpdateRequest("dev", null, true));

        postJson(project.getId(), "/batch/conditions", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(devRule.getId()), "dryRun", true,
                "conditions", List.of(Map.of("source", "HEADER", "field", "X-Mock-Case",
                        "operator", "equals", "value", "v1")))), 400);
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(devRule.getId()), "dryRun", true,
                "statusCode", 503, "contentType", "application/json",
                "responseBody", "{\"down\":true}")), 400);
        HttpMockRule reloaded = ruleRepository.findById(devRule.getId()).orElseThrow();
        assertThat(reloaded.getStatusCode()).isEqualTo(200);
        assertThat(reloaded.getMatchConditions()).isNull();
    }

    @Test
    void batchCreateConflictsAreAtomicAndForceCreatesWithoutOverwriting() throws Exception {
        Project project = project("BATCHCONFLICT");
        Environment dev = environment(project, "dev", false);
        HttpMockRule existing = ruleService.create(project.getId(),
                rule("existing dup", "/api/dup", "POST", dev.getId(), null, 200, "{\"existing\":true}", null, 0, true));

        String previewBody = """
                {"environmentId": %d, "method": "POST",
                 "range": {"type": "interfaces", "interfaces": [
                   {"method": "GET", "path": "/api/fresh"},
                   {"method": "POST", "path": "/api/dup"}
                 ]},
                 "priority": 0, "enabled": true, "permanent": true}
                """.formatted(dev.getId());
        JsonNode preview = postJson(project.getId(), "/batch/preview", previewBody, 200);
        assertThat(preview.get("conflicts")).hasSize(1);
        assertThat(preview.get("conflicts").get(0).get("reason").asText()).isEqualTo("existing");
        assertThat(preview.get("conflicts").get(0).get("ruleId").asLong()).isEqualTo(existing.getId());

        String createBody = JSON.writeValueAsString(Map.of("rules", preview.get("rules")));
        JsonNode conflict = postJson(project.getId(), "/batch", createBody, 409);
        assertThat(conflict.get("message").asText()).contains("未写入任何规则");
        assertThat(conflict.get("conflicts")).hasSize(1);
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId()))
                .hasSize(1);

        // force=true confirms creating both; the existing rule is untouched (not overwritten).
        JsonNode forced = postJson(project.getId(), "/batch?force=true", createBody, 201);
        assertThat(forced.get("count").asInt()).isEqualTo(2);
        List<HttpMockRule> after = ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId());
        assertThat(after).hasSize(3);
        HttpMockRule stillExisting = ruleRepository.findById(existing.getId()).orElseThrow();
        assertThat(stillExisting.getResponseBody()).isEqualTo("{\"existing\":true}");

        // Duplicate rules inside one batch are reported as a batch-duplicate before any write.
        String dupBatchBody = """
                {"environmentId": %d, "method": "GET",
                 "range": {"type": "interfaces", "interfaces": [
                   {"method": "GET", "path": "/api/twice"},
                   {"method": "GET", "path": "/api/twice"}
                 ]}}
                """.formatted(dev.getId());
        JsonNode dupPreview = postJson(project.getId(), "/batch/preview", dupBatchBody, 200);
        assertThat(dupPreview.get("count").asInt()).isEqualTo(1);
        assertThat(dupPreview.get("warnings").toString()).contains("去重 1 个重复接口");

        // Two identical rules in one request are rejected as a batch duplicate.
        HttpRuleRequest twice = rule("twice", "/api/twice", "GET", dev.getId(),
                null, 200, "{}", null, 0, true);
        JsonNode internalDup = postJson(project.getId(), "/batch", JSON.writeValueAsString(
                Map.of("rules", List.of(twice, twice))), 409);
        assertThat(internalDup.get("conflicts").toString()).contains("batch-duplicate");
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId()))
                .hasSize(3);
    }

    @Test
    void invalidSecondRuleRollsBackTheWholeBatchCreate() throws Exception {
        Project project = project("BATCHROLLBACK");
        Environment dev = environment(project, "dev", false);
        HttpRuleRequest valid = rule("first valid", "/api/rollback-a", "GET", dev.getId(),
                null, 200, "{\"ok\":true}", null, 0, true);
        HttpRuleRequest invalid = rule("second invalid", "/api/rollback-b", "TRACE", dev.getId(),
                null, 200, "{\"ok\":true}", null, 0, true);

        JsonNode error = postJson(project.getId(), "/batch", JSON.writeValueAsString(
                Map.of("rules", List.of(valid, invalid))), 400);
        assertThat(error.get("message").asText()).contains("Unsupported HTTP method");
        assertThat(ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(project.getId())).isEmpty();
    }

    @Test
    void batchConditionsDryRunCommitAndIdempotentReplay() throws Exception {
        Project project = project("BATCHCOND");
        Environment dev = environment(project, "dev", false);
        HttpMockRule a = ruleService.create(project.getId(),
                rule("rule a", "/api/a/**", "GET", dev.getId(), null, 200, "{\"a\":true}", null, 0, true));
        HttpMockRule b = ruleService.create(project.getId(),
                rule("rule b", "/api/b", "GET", dev.getId(), null, 200, "{\"b\":true}", null, 0, true));
        // A more precise enabled rule shadows the broader one in the dry-run shadow list.
        ruleService.create(project.getId(),
                rule("precise", "/api/a/exact", "GET", dev.getId(), null, 200, "{\"exact\":true}", null, 0, true));

        String dryBody = JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(b.getId(), a.getId()),
                "dryRun", true,
                "conditions", List.of(Map.of("source", "HEADER", "field", "X-Mock-Case",
                        "operator", "equals", "value", "v1"))));
        JsonNode dry = postJson(project.getId(), "/batch/conditions", dryBody, 200);
        assertThat(dry.get("affected").asInt()).isEqualTo(2);
        assertThat(dry.get("dryRun").asBoolean()).isTrue();
        assertThat(dry.get("shadowed")).hasSize(1);
        assertThat(dry.get("shadowed").get(0).get("shadowedBy").get("path").asText())
                .isEqualTo("/api/a/exact");
        assertThat(ruleRepository.findById(a.getId()).orElseThrow().getMatchConditions()).isNull();

        String commitBody = JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(b.getId(), a.getId()),
                "idempotencyKey", "idem-cond-1",
                "conditions", List.of(Map.of("source", "HEADER", "field", "X-Mock-Case",
                        "operator", "equals", "value", "v1"))));
        JsonNode committed = postJson(project.getId(), "/batch/conditions", commitBody, 200);
        assertThat(committed.get("affected").asInt()).isEqualTo(2);
        assertThat(committed.get("dryRun").asBoolean()).isFalse();
        assertThat(committed.get("replayed").asBoolean()).isFalse();
        assertThat(committed.get("rules")).hasSize(2);
        // Entity responses keep matchConditions as its stored JSON string; parse it to assert content.
        JsonNode storedConditions = JSON.readTree(
                committed.get("rules").get(0).get("matchConditions").asText());
        assertThat(storedConditions).hasSize(1);
        assertThat(storedConditions.get(0).get("field").asText()).isEqualTo("X-Mock-Case");

        JsonNode replay = postJson(project.getId(), "/batch/conditions", commitBody, 200);
        assertThat(replay.get("replayed").asBoolean()).isTrue();
        assertThat(replay.get("affected").asInt()).isEqualTo(2);
        HttpMockRule reloadedA = ruleRepository.findById(a.getId()).orElseThrow();
        assertThat(reloadedA.getMatchConditions().split("X-Mock-Case", -1)).hasSize(2);

        mockMvc.perform(get("/mock/" + project.getCode() + "/api/a")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/a")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/b")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isOk());

        // A second batch appends another condition with AND semantics (no existing condition lost).
        JsonNode second = postJson(project.getId(), "/batch/conditions", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId()),
                "conditions", List.of(Map.of("source", "QUERY", "field", "tenant",
                        "operator", "equals", "value", "t1")))), 200);
        assertThat(second.get("affected").asInt()).isEqualTo(1);
        assertThat(JSON.readTree(second.get("rules").get(0).get("matchConditions").asText())).hasSize(2);

        mockMvc.perform(get("/mock/" + project.getCode() + "/api/a")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/a?tenant=t1")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev")
                        .header("X-Mock-Case", "v1"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"a\":true}"));

        // Invalid condition source is rejected and changes nothing.
        String storedBeforeInvalid = ruleRepository.findById(a.getId()).orElseThrow().getMatchConditions();
        postJson(project.getId(), "/batch/conditions", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId()),
                "conditions", List.of(Map.of("source", "IP", "field", "x",
                        "operator", "equals", "value", "v")))), 400);
        assertThat(ruleRepository.findById(a.getId()).orElseThrow().getMatchConditions())
                .isEqualTo(storedBeforeInvalid);
    }

    @Test
    void batchConditionUpdateRollsBackMidTransactionOnConflict() {
        Project project = project("BATCHROLLBACKUPD");
        Environment dev = environment(project, "dev", false);
        MatchCondition base = new MatchCondition("HEADER", "X-Base", "equals", TextNode.valueOf("1"));
        HttpMockRule alice = ruleService.create(project.getId(),
                rule("alice", "/api/same", "GET", dev.getId(), null, 200, "{\"who\":\"alice\"}",
                List.of(base), 0, true), true, null);
        HttpMockRule bob = ruleService.create(project.getId(),
                rule("bob", "/api/same", "GET", dev.getId(), null, 200, "{\"who\":\"bob\"}",
                List.of(base), 0, true), true, null);
        setOwner(alice.getId(), "alice");
        setOwner(bob.getId(), "bob");

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("reviewer", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertThatThrownBy(() -> batchService.updateConditions(project.getId(),
                new BatchConditionsRequest(List.of(alice.getId(), bob.getId()),
                        List.of(new MatchCondition("HEADER", "X-Mock-Case", "equals",
                                TextNode.valueOf("v1"))), false, null)))
                .isInstanceOf(ConflictException.class);

        // The first update must have been rolled back together with the failing second one.
        HttpMockRule reloadedAlice = ruleRepository.findById(alice.getId()).orElseThrow();
        HttpMockRule reloadedBob = ruleRepository.findById(bob.getId()).orElseThrow();
        assertThat(reloadedAlice.getMatchConditions()).doesNotContain("X-Mock-Case");
        assertThat(reloadedBob.getMatchConditions()).doesNotContain("X-Mock-Case");
    }

    @Test
    void batchResponseDryRunMixedDetectionCommitAndInvalidJsonRejected() throws Exception {
        Project project = project("BATCHRESP");
        Environment dev = environment(project, "dev", false);
        HttpMockRule a = ruleService.create(project.getId(),
                rule("resp a", "/api/resp-a", "GET", dev.getId(), null, 200, "{\"a\":1}", null, 0, true));
        HttpMockRule b = ruleService.create(project.getId(),
                rule("resp b", "/api/resp-b", "GET", dev.getId(), null, 201, "{\"b\":2}", null, 0, true));

        String dryBody = JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "statusCode", 503, "contentType", "application/json",
                "responseBody", "{\"down\":true}", "dryRun", true));
        JsonNode dry = postJson(project.getId(), "/batch/response", dryBody, 200);
        assertThat(dry.get("affected").asInt()).isEqualTo(2);
        assertThat(dry.get("dryRun").asBoolean()).isTrue();
        assertThat(dry.get("mixedResponses").asBoolean()).isTrue();
        assertThat(ruleRepository.findById(a.getId()).orElseThrow().getStatusCode()).isEqualTo(200);

        String commitBody = JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "statusCode", 503, "contentType", "application/json",
                "responseBody", "{\"down\":true}", "delayMs", 5,
                "idempotencyKey", "idem-resp-1"));
        JsonNode committed = postJson(project.getId(), "/batch/response", commitBody, 200);
        assertThat(committed.get("affected").asInt()).isEqualTo(2);
        assertThat(committed.get("mixedResponses").asBoolean()).isTrue();
        HttpMockRule reloadedA = ruleRepository.findById(a.getId()).orElseThrow();
        HttpMockRule reloadedB = ruleRepository.findById(b.getId()).orElseThrow();
        assertThat(reloadedA.getStatusCode()).isEqualTo(503);
        assertThat(reloadedB.getStatusCode()).isEqualTo(503);
        assertThat(reloadedA.getResponseBody()).isEqualTo("{\"down\":true}");
        assertThat(reloadedA.getDelayMs()).isEqualTo(5);
        assertThat(reloadedB.getDelayMs()).isEqualTo(5);

        JsonNode replay = postJson(project.getId(), "/batch/response", commitBody, 200);
        assertThat(replay.get("replayed").asBoolean()).isTrue();
        assertThat(replay.get("affected").asInt()).isEqualTo(2);

        mockMvc.perform(get("/mock/" + project.getCode() + "/api/resp-a")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("X-Mock-Delay-Ms", "5"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"down\":true}"));
        mockMvc.perform(get("/mock/" + project.getCode() + "/api/resp-b")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .content().string("{\"down\":true}"));

        // Invalid JSON response body is rejected and leaves the stored response untouched.
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId(), b.getId()),
                "statusCode", 500, "contentType", "application/json",
                "responseBody", "{not-json")), 400);
        assertThat(ruleRepository.findById(a.getId()).orElseThrow().getStatusCode()).isEqualTo(503);
        // Out-of-range status code is rejected up front.
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(a.getId()),
                "statusCode", 999, "responseBody", "{}")), 400);
    }

    @Test
    void batchResponseKeepsFaultsUntouchedUnlessAskedAndReportsMixedFaultModes() throws Exception {
        Project project = project("BATCHFAULT");
        Environment dev = environment(project, "dev", false);
        HttpMockRule breaker = ruleService.create(project.getId(), new HttpRuleRequest(
                "fault a", "/api/fault-a", "GET", null, null, "NONE", null, 200, "application/json",
                "{\"a\":1}", null, 0, 0, true, dev.getId(), null, true, null, null, null, null, null,
                new FaultInjection("reset", null)));
        HttpMockRule plain = ruleService.create(project.getId(), new HttpRuleRequest(
                "fault b", "/api/fault-b", "GET", null, null, "NONE", null, 200, "application/json",
                "{\"b\":2}", null, 0, 0, true, dev.getId(), null, true, null, null, null, null, null,
                null));

        // 不带 faultInjection 就是「保持不变」：改响应体不能顺手清掉同事的断连测试。
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(breaker.getId(), plain.getId()),
                "statusCode", 200, "contentType", "application/json",
                "responseBody", "{\"v\":2}")), 200);
        assertThat(ruleRepository.findById(breaker.getId()).orElseThrow().getFaultInjection())
                .isEqualTo(new FaultInjection("reset", null));
        assertThat(ruleRepository.findById(plain.getId()).orElseThrow().getFaultInjection()).isNull();
        assertThat(ruleRepository.findById(breaker.getId()).orElseThrow().getResponseBody())
                .isEqualTo("{\"v\":2}");

        // 一批里状态码/响应体已经一致，只剩「有人断连、有人正常」的差异时，统一覆盖依然值得提醒。
        JsonNode dry = postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(breaker.getId(), plain.getId()),
                "statusCode", 200, "contentType", "application/json",
                "responseBody", "{\"v\":3}", "dryRun", true)), 200);
        assertThat(dry.get("mixedResponses").asBoolean()).isTrue();

        // 明确要求「正常」才清掉故障。
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(breaker.getId(), plain.getId()),
                "statusCode", 200, "contentType", "application/json",
                "responseBody", "{\"v\":4}", "faultInjection", Map.of("mode", "none"))), 200);
        assertThat(ruleRepository.findById(breaker.getId()).orElseThrow().getFaultInjection()).isNull();

        // 非法挂起时长就地拒绝，库里的配置不动。
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(plain.getId()),
                "statusCode", 200, "contentType", "application/json",
                "responseBody", "{\"v\":5}", "faultInjection",
                Map.of("mode", "timeout", "holdMs", 5))), 400);
        assertThat(ruleRepository.findById(plain.getId()).orElseThrow().getFaultInjection()).isNull();
        assertThat(ruleRepository.findById(plain.getId()).orElseThrow().getResponseBody())
                .isEqualTo("{\"v\":4}");

        // 合法超时写进去后原样落库（真实断连行为由 HttpFaultInjectionIntegrationTest 在 socket 上证明）。
        postJson(project.getId(), "/batch/response", JSON.writeValueAsString(Map.of(
                "ruleIds", List.of(plain.getId()),
                "statusCode", 200, "contentType", "application/json",
                "responseBody", "{\"v\":6}", "faultInjection",
                Map.of("mode", "timeout", "holdMs", 1000))), 200);
        assertThat(ruleRepository.findById(plain.getId()).orElseThrow().getFaultInjection())
                .isEqualTo(new FaultInjection("timeout", 1000));
    }

    @Test
    void batchPreviewCarriesTheResponseModeIntoRulesAndTheEntryPointBreaksTheConnection()
            throws Exception {
        Project project = project("BATCHMODE");
        Environment dev = environment(project, "dev", false);

        // 批量向导选好「超时」后，预览出来的每条规则都要带上它，否则确认页说的和落库的不一致。
        String previewBody = """
                {"environmentId": %d, "method": "any",
                 "range": {"type": "prefix", "pathPrefix": "/api/slowpay/"},
                 "response": {"statusCode": 200, "contentType": "application/json",
                              "responseBody": "{\\"ok\\":true}", "delayMs": 0,
                              "faultInjection": {"mode": "timeout", "holdMs": 1000}},
                 "priority": 0, "enabled": true, "permanent": true}
                """.formatted(dev.getId());
        JsonNode preview = postJson(project.getId(), "/batch/preview", previewBody, 200);
        JsonNode previewRule = preview.get("rules").get(0);
        assertThat(previewRule.path("faultInjection").path("mode").asText()).isEqualTo("timeout");
        assertThat(previewRule.path("faultInjection").path("holdMs").asInt()).isEqualTo(1000);

        // 接口清单里单条可以自己改，没改的沿用整批设置。
        String interfacePreview = """
                {"environmentId": %d, "method": "any",
                 "range": {"type": "interfaces", "interfaces": [
                   {"method": "GET", "path": "/api/one", "faultInjection": {"mode": "reset"}},
                   {"method": "GET", "path": "/api/two"}
                 ]},
                 "response": {"faultInjection": {"mode": "timeout", "holdMs": 2000}},
                 "enabled": true, "permanent": true}
                """.formatted(dev.getId());
        JsonNode interfaces = postJson(project.getId(), "/batch/preview", interfacePreview, 200)
                .get("rules");
        assertThat(interfaces.get(0).path("faultInjection").path("mode").asText()).isEqualTo("reset");
        // 断连没有挂起时长：单条覆盖时服务端把残留数字清掉了。
        assertThat(interfaces.get(0).path("faultInjection").has("holdMs")).isFalse();
        assertThat(interfaces.get(1).path("faultInjection").path("mode").asText()).isEqualTo("timeout");
        assertThat(interfaces.get(1).path("faultInjection").path("holdMs").asInt()).isEqualTo(2000);

        String createBody = JSON.writeValueAsString(Map.of(
                "rules", preview.get("rules"), "idempotencyKey", "idem-mode-1"));
        postJson(project.getId(), "/batch", createBody, 201);
        HttpMockRule stored = ruleRepository
                .findByProjectIdOrderByPriorityDescIdAsc(project.getId()).get(0);
        assertThat(stored.getFaultInjection()).isEqualTo(new FaultInjection("timeout", 1000));

        // 入口把真实的 response 交给服务层：证据头已经发出，响应体一个字节都不会到调用方手里。
        MvcResult hit = mockMvc.perform(get("/mock/" + project.getCode() + "/api/slowpay/orders")
                        .header("Host", "localhost")
                        .header("X-Mock-Env", "dev"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(hit.getResponse().getHeader("X-Mock-Result")).isEqualTo("HIT");
        assertThat(hit.getResponse().getHeader("X-Mock-Fault")).isEqualTo("timeout");
        assertThat(hit.getResponse().getHeader("X-Mock-Fault-Hold-Ms")).isEqualTo("1000");
        assertThat(hit.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private JsonNode postJson(Long projectId, String suffix, String body, int expectedStatus)
            throws Exception {
        MvcResult result = mockMvc.perform(post("/api/projects/" + projectId + "/http-rules" + suffix)
                        .header("Host", "localhost")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        String responseBody = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus())
                .as("POST %s body=%s response=%s", suffix, body, responseBody)
                .isEqualTo(expectedStatus);
        return responseBody.isBlank() ? JSON.nullNode() : JSON.readTree(responseBody);
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private Environment environment(Project project, String code, boolean production) {
        return projectService.createEnvironment(project.getId(),
                new EnvironmentRequest(code, code + " env", null, production));
    }

    private HttpRuleRequest rule(String name, String path, String method, Long envId,
                                 Map<String, String> headers, int statusCode, String body,
                                 List<MatchCondition> conditions, int priority, boolean enabled) {
        return new HttpRuleRequest(name, path, method, headers, null, "NONE", null,
                statusCode, "application/json", body, null, 0, priority, enabled,
                envId, null, true, null, null, null, null, conditions);
    }

    private void setOwner(Long ruleId, String owner) {
        HttpMockRule rule = ruleRepository.findById(ruleId).orElseThrow();
        rule.setCreatedBy(owner);
        ruleRepository.save(rule);
    }
}
