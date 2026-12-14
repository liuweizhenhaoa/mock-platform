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
                "random", List.of(new ResponseStep(200, null, "{}", null, null)))))
                .hasMessageContaining("last");
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(99, null, "{}", null, null)))))
                .hasMessageContaining("状态码");
        assertThatThrownBy(() -> ResponseSequenceSupport.normalize(new ResponseSequence(
                "last", List.of(new ResponseStep(200, null, "{}", null, 60001)))))
                .hasMessageContaining("延迟");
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
