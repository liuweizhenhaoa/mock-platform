package com.example.mockplatform.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * Ordered responses for one HTTP rule. {@code last} keeps answering with the final step once
 * every step was used; {@code loop} starts over. Counters live in memory only.
 */
public record ResponseSequence(String mode, List<ResponseStep> steps) {

    public static final String MODE_LAST = "last";
    public static final String MODE_LOOP = "loop";

    @JsonIgnore
    public boolean isEmpty() {
        return steps == null || steps.isEmpty();
    }
}
