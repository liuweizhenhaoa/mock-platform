package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B2/B3: source-IP and agent targeting must use the TCP peer address only, and an IP-targeted
 * rule must win over a catch-all rule of the same priority.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:iptarget;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class IpTargetingIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private MethodRuleService methodRuleService;
    @Autowired
    private LogService logService;

    @Test
    void httpRulesOnlyAnswerTheConfiguredSourceAddress() {
        Project project = project("IPHTTP");
        httpRuleService.create(project.getId(), httpRule("fallback", "/ip-route", "fallback", null));
        HttpMockRule targeted = httpRuleService.create(project.getId(),
                httpRule("targeted", "/ip-route", "targeted", "127.0.0.2/32"));

        ResponseEntity<byte[]> fromLocal = hit(project, "/ip-route", "127.0.0.1");
        assertThat(body(fromLocal)).contains("fallback");

        ResponseEntity<byte[]> fromTarget = hit(project, "/ip-route", "127.0.0.2");
        assertThat(body(fromTarget)).contains("targeted");
        assertThat(fromTarget.getHeaders().getFirst("X-Mock-Rule-Id"))
                .isEqualTo(String.valueOf(targeted.getId()));

        String traceId = fromTarget.getHeaders().getFirst("X-Mock-Trace-Id");
        InvocationLog log = logService.query(project.getId(), "HTTP", true, null, traceId, 0, 20)
                .getContent().get(0);
        assertThat(log.getRemoteIp()).isEqualTo("127.0.0.2");

        // A spoofed X-Forwarded-For header must not redirect matching.
        MockHttpServletRequest spoofed = request(project, "/ip-route", "127.0.0.1");
        spoofed.addHeader("X-Forwarded-For", "127.0.0.2");
        assertThat(body(httpMockService.handle(project.getCode(), spoofed))).contains("fallback");
    }

    @Test
    void methodRulesAreFilteredAndOrderedByTheirTargetingConditions() {
        Project project = project("IPMETHOD");
        MethodMockRule general = methodRule(project, "general", null, null);
        MethodMockRule ipTarget = methodRule(project, "ipTarget", "127.0.0.2", null);
        MethodMockRule agentTarget = methodRule(project, "agentTarget", null, "agent-x");

        assertThat(ids(methodRuleService.rulesForAgent(project.getCode(), null, "127.0.0.1", "agent-y")))
                .containsExactly(general.getId());

        assertThat(ids(methodRuleService.rulesForAgent(project.getCode(), null, "127.0.0.2", "agent-y")))
                .containsExactly(ipTarget.getId(), general.getId());

        assertThat(ids(methodRuleService.rulesForAgent(project.getCode(), null, "127.0.0.1", "agent-x")))
                .containsExactly(agentTarget.getId(), general.getId());

        assertThat(ids(methodRuleService.rulesForAgent(project.getCode(), null, "127.0.0.3", "agent-z")))
                .containsExactly(general.getId());
    }

    private List<Long> ids(List<com.example.mockplatform.dto.AgentRule> rules) {
        return rules.stream().map(com.example.mockplatform.dto.AgentRule::ruleId).toList();
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest httpRule(String name, String path, String responseMarker, String sourceIps) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{\"source\":\"" + responseMarker + "\"}", null, 0, 0,
                true, null, null, true, sourceIps, null);
    }

    private MethodMockRule methodRule(Project project, String methodName, String targetIps,
                                      String targetAgentIds) {
        return methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.example.TargetProbe", methodName, "NONE", null, "\"ok\"", 0, true,
                null, null, null, true, targetIps, targetAgentIds));
    }

    private ResponseEntity<byte[]> hit(Project project, String path, String remoteAddress) {
        return httpMockService.handle(project.getCode(), request(project, path, remoteAddress));
    }

    private MockHttpServletRequest request(Project project, String path, String remoteAddress) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/mock/" + project.getCode() + path);
        request.setRemoteAddr(remoteAddress);
        request.addHeader("X-Mock-Env", "default");
        return request;
    }

    private String body(ResponseEntity<byte[]> response) {
        return new String(response.getBody(), StandardCharsets.UTF_8);
    }
}
