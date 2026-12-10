package com.example.mockplatform.service;

import com.example.mockplatform.dto.EnvironmentCloneRequest;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.HttpRuleCloneRequest;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.MethodRuleCloneRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.MqRuleCloneRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Clone coverage for HTTP rules, environments and whole projects. Copies must never silently
 * start answering traffic: a single-rule clone defaults to disabled, while a project clone
 * disables every copied rule and leaves the source untouched.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:clone;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class CloneIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private EnvironmentCloneService environmentCloneService;
    @Autowired
    private MqService mqService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private MethodMockRuleRepository methodRuleRepository;
    @Autowired
    private PortabilityService portabilityService;
    @Autowired
    private MockMvc mockMvc;

    @Test
    void ruleCloneCopiesConfigurationButStaysDisabled() {
        Project project = project("RULECLONE");
        HttpMockRule source = httpRuleService.create(project.getId(), request("pay-callback",
                "/pay/callback", true, null));

        HttpMockRule clone = httpRuleService.clone(source.getId(),
                new HttpRuleCloneRequest(null, null, null));

        assertThat(clone.getId()).isNotEqualTo(source.getId());
        assertThat(clone.getProjectId()).isEqualTo(project.getId());
        assertThat(clone.getEnvironmentId()).isEqualTo(source.getEnvironmentId());
        assertThat(clone.getName()).isEqualTo("pay-callback（副本）");
        assertThat(clone.getPath()).isEqualTo(source.getPath());
        assertThat(clone.getMethod()).isEqualTo(source.getMethod());
        assertThat(clone.getResponseBody()).isEqualTo(source.getResponseBody());
        assertThat(clone.isEnabled()).isFalse();
        assertThat(source.isEnabled()).isTrue();
    }

    @Test
    void ruleCloneCanTargetAnotherEnvironmentAndPreserveExpiry() {
        Project project = project("RULEENVCLONE");
        Environment target = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("staging", "预发", null, false));
        Instant expiry = Instant.now().plusSeconds(3600);
        HttpMockRule source = httpRuleService.create(project.getId(), request("refund",
                "/refund", true, expiry));

        HttpMockRule clone = httpRuleService.clone(source.getId(),
                new HttpRuleCloneRequest("refund-copy", true, target.getId()));

        assertThat(clone.getEnvironmentId()).isEqualTo(target.getId());
        assertThat(clone.getName()).isEqualTo("refund-copy");
        assertThat(clone.isEnabled()).isTrue();
        assertThat(clone.getExpiresAt()).isEqualTo(expiry);
    }

    @Test
    void ruleCloneCanOverrideNameAndPath() {
        Project project = project("RULEPATHCLONE");
        HttpMockRule source = httpRuleService.create(project.getId(), request("refund",
                "/refund", true, null));

        HttpMockRule clone = httpRuleService.clone(source.getId(),
                new HttpRuleCloneRequest("refund-v2", "/refund/v2", false, null));

        assertThat(clone.getName()).isEqualTo("refund-v2");
        assertThat(clone.getPath()).isEqualTo("/refund/v2");
        assertThat(clone.isEnabled()).isFalse();
        assertThat(source.getPath()).isEqualTo("/refund");
    }

    @Test
    void environmentCloneCopiesItsRulesAndIsNeverDefaultOrProduction() {
        Project project = project("ENVCLONE");
        Environment source = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("qa", "测试", "来源环境", false));
        httpRuleService.create(project.getId(), requestForEnvironment("qa-rule", "/qa", source.getId()));

        Environment clone = environmentCloneService.clone(source,
                new EnvironmentCloneRequest(null, null, true));

        assertThat(clone.getCode()).isEqualTo("qa-copy");
        assertThat(clone.getName()).isEqualTo("测试（副本）");
        assertThat(clone.isDefault()).isFalse();
        assertThat(clone.isProduction()).isFalse();
        assertThat(httpRuleService.list(project.getId(), clone.getCode()))
                .singleElement()
                .satisfies(rule -> {
                    assertThat(rule.getName()).isEqualTo("qa-rule（副本）");
                    assertThat(rule.isEnabled()).isTrue();
                });
    }

    @Test
    void environmentCloneCanSkipRules() {
        Project project = project("ENVONLY");
        Environment source = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("qa2", "测试2", null, false));
        httpRuleService.create(project.getId(), requestForEnvironment("qa2-rule", "/qa2", source.getId()));

        Environment clone = environmentCloneService.clone(source,
                new EnvironmentCloneRequest("qa2-empty", "空环境", false));

        assertThat(clone.getCode()).isEqualTo("qa2-empty");
        assertThat(httpRuleService.list(project.getId(), clone.getCode())).isEmpty();
    }

    @Test
    void projectCloneDeepCopiesEnvironmentsAndDisablesRules() {
        Project source = project("PROJCLONE");
        projectService.createEnvironment(source.getId(),
                new EnvironmentRequest("staging", "预发", "staging env", false));
        httpRuleService.create(source.getId(), request("order", "/order", true, null));

        ImportResult result = portabilityService.cloneProject(source.getId(),
                new com.example.mockplatform.dto.ProjectCloneRequest(null, null));

        assertThat(result.projectId()).isNotEqualTo(source.getId());
        assertThat(result.projectCode()).startsWith(source.getCode() + "-");
        assertThat(result.projectName()).isEqualTo(source.getName() + "（副本）");
        Project copy = projectService.get(result.projectId());
        assertThat(projectService.listEnvironments(copy.getId()))
                .extracting(Environment::getCode)
                .contains("default", "staging");
        assertThat(httpRuleService.list(copy.getId(), null))
                .isNotEmpty()
                .allSatisfy(rule -> assertThat(rule.isEnabled()).isFalse());
        assertThat(httpRuleService.list(source.getId(), null))
                .singleElement()
                .satisfies(rule -> assertThat(rule.isEnabled()).isTrue());
    }

    @Test
    void mqRuleCloneCopiesConfigurationButStaysDisabled() {
        Project project = project("MQCLONE");
        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("orders", null));
        MqRule source = mqService.createRule(topic.getId(), new MqRuleRequest("ack", "CONTAINS", "PAID",
                "{\"ok\":true}", 120, true, null, true, null));

        MqRule clone = mqService.clone(source.getId(), new MqRuleCloneRequest(null, null, null));

        assertThat(clone.getId()).isNotEqualTo(source.getId());
        assertThat(clone.getTopicId()).isEqualTo(topic.getId());
        assertThat(clone.getEnvironmentId()).isEqualTo(source.getEnvironmentId());
        assertThat(clone.getName()).isEqualTo("ack（副本）");
        assertThat(clone.getMatchType()).isEqualTo("CONTAINS");
        assertThat(clone.getMatchValue()).isEqualTo("PAID");
        assertThat(clone.getReplyBody()).isEqualTo(source.getReplyBody());
        assertThat(clone.getDelayMs()).isEqualTo(120);
        assertThat(clone.getExpiresAt()).isNull();
        assertThat(clone.isEnabled()).isFalse();
        assertThat(source.isEnabled()).isTrue();
    }

    @Test
    void methodRuleCloneStaysDisabledAndDropsAnnotationProvenance() {
        Project project = project("METHODCLONE");
        MethodMockRule source = methodRuleService.create(project.getId(), methodRequest("OrderService",
                "pay", "EQUALS", "\"PAID\"", true), false, null);
        source.setSource(AnnotationRuleService.SOURCE_ANNOTATION);
        source.setAnnotationKey("OrderService#pay");
        source.setAgentId("agent-1");
        source.setParamTypes("java.lang.String");
        methodRuleRepository.save(source);

        MethodMockRule clone = methodRuleService.clone(source.getId(),
                new MethodRuleCloneRequest(null, null));

        assertThat(clone.getId()).isNotEqualTo(source.getId());
        assertThat(clone.getProjectId()).isEqualTo(project.getId());
        assertThat(clone.getEnvironmentId()).isEqualTo(source.getEnvironmentId());
        assertThat(clone.getClassName()).isEqualTo("OrderService");
        assertThat(clone.getMethodName()).isEqualTo("pay");
        assertThat(clone.getArgMatchType()).isEqualTo("EQUALS");
        assertThat(clone.getArgMatchValue()).isEqualTo("\"PAID\"");
        assertThat(clone.getReturnJson()).isEqualTo(source.getReturnJson());
        assertThat(clone.getParamTypes()).isEqualTo("java.lang.String");
        assertThat(clone.getSource()).isEqualTo(AnnotationRuleService.SOURCE_MANUAL);
        assertThat(clone.getAnnotationKey()).isNull();
        assertThat(clone.getAgentId()).isNull();
        assertThat(clone.getValidationStatus()).isEqualTo("UNVERIFIED");
        assertThat(clone.isEnabled()).isFalse();
        assertThat(source.isEnabled()).isTrue();
    }

    @Test
    void cloneEndpointsAreWired() throws Exception {
        Project project = project("APICLONE");
        HttpMockRule rule = httpRuleService.create(project.getId(), request("api", "/api-clone", true, null));

        mockMvc.perform(post("/api/http-rules/" + rule.getId() + "/clone").with(loopback()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("api（副本）"))
                .andExpect(jsonPath("$.enabled").value(false));

        mockMvc.perform(post("/api/environments/" + rule.getEnvironmentId() + "/clone")
                        .contentType("application/json")
                        .content("{\"code\":\"api-env-copy\"}").with(loopback()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("api-env-copy"))
                .andExpect(jsonPath("$.isDefault").value(false));

        mockMvc.perform(post("/api/projects/" + project.getId() + "/clone")
                        .contentType("application/json")
                        .content("{}").with(loopback()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.projectCode").value(org.hamcrest.Matchers.startsWith(project.getCode() + "-")))
                .andExpect(jsonPath("$.mode").value("clone"));

        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest("api-topic", null));
        MqRule mqRule = mqService.createRule(topic.getId(), new MqRuleRequest("mq-api", "ANY", null,
                "{\"ok\":true}", 0, true, null, true, null));
        mockMvc.perform(post("/api/mq/rules/" + mqRule.getId() + "/clone").with(loopback()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("mq-api（副本）"))
                .andExpect(jsonPath("$.enabled").value(false));

        MethodMockRule methodRule = methodRuleService.create(project.getId(),
                methodRequest("ApiService", "run", "NONE", null, true), false, null);
        mockMvc.perform(post("/api/method-rules/" + methodRule.getId() + "/clone").with(loopback()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.source").value(AnnotationRuleService.SOURCE_MANUAL));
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

    private HttpRuleRequest request(String name, String path, boolean enabled, Instant expiresAt) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, 0, 0, enabled, null,
                expiresAt, expiresAt == null, null, null);
    }

    private HttpRuleRequest requestForEnvironment(String name, String path, Long environmentId) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{\"ok\":true}", null, 0, 0, true, environmentId,
                null, true, null, null);
    }

    private MethodRuleRequest methodRequest(String className, String methodName, String argMatchType,
                                            String argMatchValue, boolean enabled) {
        return new MethodRuleRequest(className, methodName, argMatchType, argMatchValue,
                "{\"ok\":true}", 0, enabled, null, true, null, true, null, null);
    }
}
