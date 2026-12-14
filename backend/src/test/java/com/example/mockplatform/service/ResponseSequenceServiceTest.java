package com.example.mockplatform.service;

import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import com.example.mockplatform.entity.HttpMockRule;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseSequenceServiceTest {

    private final ResponseSequenceService service =
            new ResponseSequenceService(Duration.ofMinutes(5), 100);

    @Test
    void repeatsTheLastStepAndReportsCallsAndNextStep() {
        HttpMockRule rule = rule(1L, 9L, sequence(ResponseSequence.MODE_LAST,
                step(202, "processing"), step(200, "done")));

        assertThat(select(rule).step().statusCode()).isEqualTo(202);
        assertThat(select(rule).step().statusCode()).isEqualTo(200);
        assertThat(select(rule).step().statusCode()).isEqualTo(200);
        ResponseSequenceService.Selection fourth = select(rule);
        assertThat(fourth.step().statusCode()).isEqualTo(200);
        assertThat(fourth.stepNumber()).isEqualTo(2);
        assertThat(fourth.totalSteps()).isEqualTo(2);
        assertThat(fourth.callNumber()).isEqualTo(4);

        Map<String, Object> state = service.state(rule);
        assertThat(state).containsEntry("calls", 4L).containsEntry("nextStep", 2L)
                .containsEntry("steps", 2).containsEntry("mode", "last")
                .containsEntry("configured", true).containsEntry("persistent", false);
    }

    @Test
    void loopModeWrapsAround() {
        HttpMockRule rule = rule(2L, 9L, sequence(ResponseSequence.MODE_LOOP,
                step(202, "processing"), step(200, "done")));

        assertThat(List.of(select(rule).stepNumber(), select(rule).stepNumber(),
                select(rule).stepNumber(), select(rule).stepNumber()))
                .containsExactly(1, 2, 1, 2);
        assertThat(service.state(rule)).containsEntry("nextStep", 1L);
    }

    @Test
    void countersAreIsolatedPerRuleAndEnvironment() {
        ResponseSequence sequence = sequence(ResponseSequence.MODE_LAST,
                step(202, "processing"), step(200, "done"));
        HttpMockRule first = rule(3L, 9L, sequence);
        HttpMockRule secondEnvironment = rule(3L, 10L, sequence);

        assertThat(select(first).stepNumber()).isEqualTo(1);
        assertThat(select(first).stepNumber()).isEqualTo(2);
        assertThat(select(secondEnvironment).stepNumber()).isEqualTo(1);
        assertThat(service.state(secondEnvironment)).containsEntry("calls", 1L);
    }

    @Test
    void resetStartsOverWithoutTouchingTheConfiguration() {
        HttpMockRule rule = rule(4L, 9L, sequence(ResponseSequence.MODE_LAST,
                step(202, "processing"), step(200, "done")));
        select(rule);
        select(rule);

        assertThat(service.reset(rule)).containsEntry("calls", 0L)
                .containsEntry("nextStep", 1L).containsEntry("configured", true);
        assertThat(service.state(rule)).containsEntry("calls", 0L);
        assertThat(rule.getResponseSequence().steps()).hasSize(2);
        assertThat(select(rule).stepNumber()).isEqualTo(1);
    }

    @Test
    void editingTheSequenceResetsTheCounter() {
        HttpMockRule rule = rule(5L, 9L, sequence(ResponseSequence.MODE_LAST,
                step(202, "processing"), step(200, "done")));
        select(rule);
        select(rule);

        rule.setResponseSequence(sequence(ResponseSequence.MODE_LOOP,
                step(201, "created"), step(202, "processing"), step(200, "done")));
        ResponseSequenceService.Selection afterEdit = select(rule);
        assertThat(afterEdit.stepNumber()).isEqualTo(1);
        assertThat(afterEdit.step().statusCode()).isEqualTo(201);
    }

    @Test
    void idleCountersExpire() throws Exception {
        ResponseSequenceService shortTtl =
                new ResponseSequenceService(Duration.ofMillis(40), 100);
        HttpMockRule rule = rule(6L, 9L, sequence(ResponseSequence.MODE_LAST,
                step(202, "processing"), step(200, "done")));

        assertThat(shortTtl.select(rule).stepNumber()).isEqualTo(1);
        Thread.sleep(80);
        assertThat(shortTtl.state(rule)).containsEntry("calls", 0L);
        assertThat(shortTtl.select(rule).stepNumber()).isEqualTo(1);
    }

    @Test
    void rulesWithoutASequenceKeepLegacyBehaviour() {
        HttpMockRule rule = rule(7L, 9L, null);
        assertThat(service.select(rule)).isNull();
        assertThat(service.state(rule)).containsEntry("configured", false);
    }

    private ResponseSequenceService.Selection select(HttpMockRule rule) {
        ResponseSequenceService.Selection selection = service.select(rule);
        assertThat(selection).isNotNull();
        return selection;
    }

    private HttpMockRule rule(Long id, Long environmentId, ResponseSequence sequence) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setEnvironmentId(environmentId);
        rule.setResponseSequence(sequence);
        return rule;
    }

    private ResponseSequence sequence(String mode, ResponseStep... steps) {
        return new ResponseSequence(mode, List.of(steps));
    }

    private ResponseStep step(int status, String body) {
        return new ResponseStep(status, "application/json", body, null, null);
    }
}
