package com.example.mockplatform.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResponseHeaderPolicyTest {

    @Test
    void rejectsFramingHeadersThatCouldChangeMessageBoundaries() {
        for (String name : List.of("Content-Length", "Transfer-Encoding", "Connection", "Trailer")) {
            assertThatThrownBy(() -> ResponseHeaderPolicy.validateAndSanitize(Map.of(name, List.of("x"))))
                    .as("%s must be rejected", name)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("framing header");
        }
    }

    @Test
    void applyFiltersFramingHeadersEvenIfTheyReachTheResponseLayer() {
        HttpHeaders headers = new HttpHeaders();
        ResponseHeaderPolicy.apply(headers, Map.of(
                "Transfer-Encoding", List.of("chunked"),
                "Content-Length", List.of("1"),
                "X-Downstream", List.of("kept")));

        assertThat(headers).doesNotContainKey("Transfer-Encoding");
        assertThat(headers).doesNotContainKey("Content-Length");
        assertThat(headers.getFirst("X-Downstream")).isEqualTo("kept");
    }
}
