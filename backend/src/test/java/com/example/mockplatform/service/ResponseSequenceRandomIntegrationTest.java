package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Weighted random responses reuse the response-sequence pipeline: the rule stores per-step weights,
 * the runtime picks one step per call, and the same X-Mock-Sequence-* evidence tells the caller
 * which step answered and how many steps the pool had.
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:seq-random;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "mock.auth.enabled=false"
})
@AutoConfigureMockMvc
class ResponseSequenceRandomIntegrationTest {

    @Autowired
    private ProjectService projectService;
    @Autowired
    private HttpRuleService httpRuleService;
    @Autowired
    private HttpMockService httpMockService;
    @Autowired
    private ResponseSequenceService responseSequenceService;

    @Test
    void weightedRandomRuleAnswersOneStepWithSequenceEvidence() {
        Project project = projectService.create(
                new ProjectRequest("SEQRANDOM" + System.nanoTime(), "sequence random test", null));
        HttpMockRule rule = httpRuleService.create(project.getId(), rule("pay-random", "/pay/random",
                new ResponseSequence(ResponseSequence.MODE_RANDOM, List.of(
                        new ResponseStep(200, "application/json", "{\"outcome\":\"ok\"}", null, null, 9),
                        new ResponseStep(503, "application/json", "{\"outcome\":\"rare\"}", null, null, 1)))));

        ResponseEntity<byte[]> first = hit(project, "/pay/random");
        assertThat(first.getStatusCode().value()).isIn(200, 503);
        assertThat(first.getHeaders().getFirst("X-Mock-Result")).isEqualTo("HIT");
        assertThat(first.getHeaders().getFirst(ResponseSequenceService.MODE_HEADER)).isEqualTo("random");
        assertThat(first.getHeaders().getFirst(ResponseSequenceService.TOTAL_HEADER)).isEqualTo("2");
        assertThat(first.getHeaders().getFirst(ResponseSequenceService.CALLS_HEADER)).isEqualTo("1");
        assertThat(first.getHeaders().getFirst(ResponseSequenceService.STEP_HEADER)).isIn("1", "2");
        assertThat(new String(first.getBody(), StandardCharsets.UTF_8))
                .contains(first.getStatusCode().value() == 200 ? "ok" : "rare");

        Map<String, Object> state = responseSequenceService.state(rule);
        assertThat(state).containsEntry("configured", true)
                .containsEntry("mode", "random")
                .containsEntry("steps", 2)
                .containsEntry("calls", 1L)
                .containsEntry("weights", List.of(9, 1))
                .doesNotContainKey("nextStep");

        ResponseEntity<byte[]> second = hit(project, "/pay/random");
        assertThat(second.getHeaders().getFirst(ResponseSequenceService.CALLS_HEADER)).isEqualTo("2");
        assertThat(responseSequenceService.state(rule)).containsEntry("calls", 2L);
        assertThat(responseSequenceService.reset(rule)).containsEntry("calls", 0L)
                .containsEntry("weights", List.of(9, 1));
    }

    @Test
    void outOfRangeWeightIsRejectedBeforeSaving() {
        Project project = projectService.create(
                new ProjectRequest("SEQRANDOMBAD" + System.nanoTime(), "sequence random validation", null));
        assertThatThrownBy(() -> httpRuleService.create(project.getId(), rule("bad-weight", "/pay/bad",
                new ResponseSequence(ResponseSequence.MODE_RANDOM, List.of(
                        new ResponseStep(200, "application/json", "{}", null, null, 0))))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("权重需在 1-1000 之间");
    }

    private HttpRuleRequest rule(String name, String path, ResponseSequence sequence) {
        return new HttpRuleRequest(name, path, "GET", null, null, "NONE", null, 200,
                "application/json", "{\"single\":true}", null, 0, 0, true, null, null, true,
                null, null, null, sequence);
    }

    private ResponseEntity<byte[]> hit(Project project, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/mock/" + project.getCode() + path);
        request.addHeader("X-Mock-Env", "default");
        request.setContentType("application/json");
        return httpMockService.handle(project.getCode(), request);
    }
}
