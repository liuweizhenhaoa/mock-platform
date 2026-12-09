package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentHttpRule;
import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The outbound target host is validated, exported and delivered to the agent. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:targethost;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
class OutboundTargetHostIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private PortabilityService portabilityService;

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void targetHostIsNormalisedAndDeliveredOnlyToTheAgent() {
        Project project = project("TARGETHOST");
        HttpMockRule rule = httpRuleService.create(project.getId(),
                request("outbound", "  API.Example.COM:8443 "));

        assertThat(rule.getTargetHost()).isEqualTo("api.example.com:8443");

        List<AgentHttpRule> agentRules = httpRuleService.rulesForAgent(project, null);
        assertThat(agentRules).hasSize(1);
        assertThat(agentRules.get(0).targetHost()).isEqualTo("api.example.com:8443");

        assertThat(httpRuleService.create(project.getId(),
                request("wildcard-port", "*.Example.com:8443")).getTargetHost())
                .isEqualTo("*.example.com:8443");
        assertThat(httpRuleService.rulesForAgent(project, null)).hasSize(2);

        // A rule without a target host stays inbound-only and never reaches the agent feed.
        httpRuleService.create(project.getId(), request("inbound-only", null));
        assertThat(httpRuleService.rulesForAgent(project, null)).hasSize(2);
    }

    @Test
    void ipv6TargetHostsAreAcceptedAndNormalised() {
        Project project = project("IPV6TARGET");
        assertThat(httpRuleService.create(project.getId(),
                request("v6", " [::1] ")).getTargetHost()).isEqualTo("[::1]");
        assertThat(httpRuleService.create(project.getId(),
                request("v6port", "[::1]:8080")).getTargetHost()).isEqualTo("[::1]:8080");
        assertThat(httpRuleService.create(project.getId(),
                request("v6upper", "[2001:DB8::1]:8443")).getTargetHost())
                .isEqualTo("[2001:db8::1]:8443");
    }

    @Test
    void invalidTargetHostsAreRejected() {
        Project project = project("BADTARGET");
        for (String invalid : new String[]{"https://api.example.com", "api.example.com/path",
                "api example.com", "api.example.com:0", "api.example.com:70000",
                "::1", "[::1", "[::1]:0", "[1234]", "[fe80::1%25en0]"}) {
            assertThatThrownBy(() -> httpRuleService.create(project.getId(),
                    request("bad", invalid)))
                    .as(invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void exportAndImportRoundTripTheTargetHost() {
        Project project = project("EXPORTTARGET");
        httpRuleService.create(project.getId(), request("outbound", "api.example.com"));

        ExportBundle bundle = portabilityService.export(project.getId());
        assertThat(bundle.project().httpRules().get(0).targetHost())
                .isEqualTo("api.example.com");

        authenticateAsAdmin();
        var result = portabilityService.execute(write(bundle), "copy");
        ExportBundle imported = portabilityService.export(result.projectId());
        assertThat(imported.project().httpRules().get(0).targetHost())
                .isEqualTo("api.example.com");
    }

    private byte[] write(ExportBundle bundle) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsBytes(bundle);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }

    private HttpRuleRequest request(String name, String targetHost) {
        return new HttpRuleRequest(name, "/" + name, "GET", null, null, "NONE", null, 200,
                "application/json", "{}", null, 0, 0, true, null, null, true, null,
                targetHost);
    }

    private void authenticateAsAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin", "n/a",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
    }
}
