package com.example.mockplatform.service;

import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResponseSequenceSupportTest {

    @Test
    void emptyInputMeansNoSequenceAndModesAreNormalized() {
        assertThat(ResponseSequenceSupport.normalize(null)).isNull();
        assertThat(ResponseSequenceSupport.normalize(new ResponseSequence("loop", List.of())))
                .isNull();

        ResponseSequence normalized = ResponseSequenceSupport.normalize(
                new ResponseSequence(" LOOP ", List.of(
                        new ResponseStep(202, " application/json ", "{}", null, 50))));
        assertThat(normalized.mode()).isEqualTo("loop");
        assertThat(normalized.steps()).singleElement()
                .satisfies(step -> assertThat(step.contentType()).isEqualTo("application/json"));
    }

    @Test
    void rejectsInvalidStatusDelayAndMode() {
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "shuffle", List.of(new ResponseStep(200, null, "{}", null, null)))))
                .hasMessageContaining("last")
                .hasMessageContaining("random");
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(99, null, "{}", null, null)))))
                .hasMessageContaining("状态码");
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(200, null, "{}", null, 60001)))))
                .hasMessageContaining("延迟");
    }

    @Test
    void randomModeAcceptsWeightsAndDefaultsMissingOnesToOne() {
        ResponseSequence normalized = ResponseSequenceSupport.normalize(new ResponseSequence(
                " RANDOM ", List.of(
                        new ResponseStep(200, null, "{\"ok\":true}", null, null, 9),
                        new ResponseStep(503, null, "{\"ok\":false}", null, null, null))));
        assertThat(normalized.mode()).isEqualTo("random");
        assertThat(normalized.steps()).hasSize(2);
        assertThat(ResponseSequenceSupport.weightOf(normalized.steps().get(0))).isEqualTo(9);
        assertThat(ResponseSequenceSupport.weightOf(normalized.steps().get(1))).isEqualTo(1);
    }

    @Test
    void rejectsOutOfRangeWeights() {
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "random", List.of(new ResponseStep(200, null, "{}", null, null, 0)))))
                .hasMessageContaining("第 1 步权重需在 1-1000 之间");
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "random", List.of(new ResponseStep(200, null, "{}", null, null, 1),
                        new ResponseStep(200, null, "{}", null, null, 1001)))))
                .hasMessageContaining("第 2 步权重需在 1-1000 之间");
    }

    @Test
    void rejectsUnsafeHeadersAndOversizedBodies() {
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(200, null, "{}",
                        Map.of("Transfer-Encoding", List.of("chunked")), null)))))
                .hasMessageContaining("响应头");

        String huge = "x".repeat(ResponseSequenceSupport.MAX_STEP_BODY_CHARS + 1);
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(200, null, huge, null, null)))))
                .hasMessageContaining("256KB");
    }

    @Test
    void capsStepCount() {
        List<ResponseStep> steps = new ArrayList<>();
        for (int i = 0; i <= ResponseSequenceSupport.MAX_STEPS; i++) {
            steps.add(new ResponseStep(200, null, "{}", null, null));
        }
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(
                new ResponseSequence("last", steps)))
                .hasMessageContaining("最多 " + ResponseSequenceSupport.MAX_STEPS);
    }
}
