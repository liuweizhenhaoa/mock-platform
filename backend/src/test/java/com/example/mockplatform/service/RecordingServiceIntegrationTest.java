package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentRecordingItem;
import com.example.mockplatform.dto.AgentRecordingUpload;
import com.example.mockplatform.dto.GenerateRuleResult;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MockRecordingRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:recording-service;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false",
        "mock.recording.max-body-bytes=1024",
        "mock.recording.max-entries=2",
        "mock.recording.retention-seconds=600"
})
class RecordingServiceIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private RecordingService recordingService;
    @Autowired
    private MockRecordingRepository recordingRepository;
    @Autowired
    private HttpMockRuleRepository ruleRepository;

    @Test
    void ingestRedactsSecretsAndEnforcesCaps() throws Exception {
        Project project = project("REC");
        Environment environment = projectService.resolveEnvironment(project.getId(), null);
        String longBody = "{\"password\":\"p@ss\",\"token\":\"tok\",\"note\":\"" + "x".repeat(2000) + "\"}";

        recordingService.ingest(project, environment, upload(project, environment, item(
                "POST", "/pay", "access_token=secret&a=1", longBody, longBody)));

        List<MockRecording> items = recordingService.list(project, environment);
        assertThat(items).hasSize(1);
        MockRecording recording = items.get(0);
        assertThat(recording.getRequestHeaders()).doesNotContain("Bearer abc").doesNotContain("sid=1");
        assertThat(recording.getRequestHeaders()).contains("***");
        assertThat(recording.getQuery()).isEqualTo("access_token=***&a=1");
        assertThat(recording.getRequestBody()).doesNotContain("p@ss").doesNotContain("\"token\":\"tok\"");
        assertThat(recording.isRequestTruncated()).isTrue();
        assertThat(recording.isResponseTruncated()).isTrue();
        assertThat(recording.getExpiresAt()).isAfter(recording.getRecordedAt());
    }

    @Test
    void entriesAreCappedToNewestAndClearRemovesThem() {
        Project project = project("REC-CAP");
        Environment environment = projectService.resolveEnvironment(project.getId(), null);
        recordingService.ingest(project, environment, upload(project, environment, item(
                "GET", "/one", null, null, "{}")));
        recordingService.ingest(project, environment, upload(project, environment, item(
                "GET", "/two", null, null, "{}")));
        recordingService.ingest(project, environment, upload(project, environment, item(
                "GET", "/three", null, null, "{}")));

        List<MockRecording> items = recordingService.list(project, environment);
        assertThat(items).hasSize(2);
        assertThat(items).extracting(MockRecording::getPath).containsExactly("/three", "/two");

        recordingService.clear(project.getId(), environment.getId());
        assertThat(recordingService.list(project, environment)).isEmpty();
    }

    @Test
    void generatedRuleIsDisabledAndDuplicateNeedsConfirmation() {
        Project project = project("REC-RULE");
        Environment environment = projectService.resolveEnvironment(project.getId(), null);
        recordingService.ingest(project, environment, upload(project, environment, item(
                "POST", "/pay", null, "{\"a\":1}", "{\"success\":true}")));
        MockRecording recording = recordingService.list(project, environment).get(0);

        GenerateRuleResult first = recordingService.generateRule(recording, false);
        assertThat(first.created()).isTrue();
        assertThat(first.duplicate()).isFalse();
        HttpMockRule rule = ruleRepository.findById(first.ruleId()).orElseThrow();
        assertThat(rule.isEnabled()).isFalse();
        assertThat(rule.getMethod()).isEqualTo("POST");
        assertThat(rule.getPath()).isEqualTo("/pay");
        assertThat(rule.getResponseBody()).contains("success");
        assertThat(rule.getTargetHost()).isEqualTo("pay.example.com:8443");
        assertThat(rule.getExpiresAt()).isNull();

        GenerateRuleResult duplicate = recordingService.generateRule(recording, false);
        assertThat(duplicate.created()).isFalse();
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.existingRules()).hasSize(1);

        GenerateRuleResult forced = recordingService.generateRule(recording, true);
        assertThat(forced.created()).isTrue();
        assertThat(ruleRepository.findAll().stream()
                .filter(r -> r.getProjectId().equals(project.getId()))).hasSize(2);
    }

    private AgentRecordingUpload upload(Project project, Environment environment,
                                       AgentRecordingItem item) {
        return new AgentRecordingUpload(project.getCode(), environment.getCode(), "agent-test",
                List.of(item));
    }

    private AgentRecordingItem item(String method, String path, String query,
                                    String requestBody, String responseBody) {
        return new AgentRecordingItem(method, path, query, "pay.example.com:8443",
                Map.of("Authorization", List.of("Bearer abc"), "Cookie", List.of("sid=1"),
                        "Content-Type", List.of("application/json")),
                requestBody, false, false,
                201, Map.of("Content-Type", List.of("application/json"),
                        "Set-Cookie", List.of("sid=1; HttpOnly")),
                responseBody, false, false, "application/json", 42L, null);
    }

    private Project project(String prefix) {
        String code = prefix + System.nanoTime();
        return projectService.create(new ProjectRequest(code, prefix + " test", null));
    }
}
