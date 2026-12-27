package com.example.mockplatform.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * Responses for one HTTP rule. {@code last} keeps answering with the final step once every step
 * was used, {@code loop} starts over, and {@code random} picks one step per call by each step's
 * {@code weight} (null counts as 1). Counters live in memory only.
 */
public record ResponseSequence(String mode, List<ResponseStep> steps) {

    public static final String MODE_LAST = "last";
    public static final String MODE_LOOP = "loop";
    public static final String MODE_RANDOM = "random";

    @JsonIgnore
    public boolean isEmpty() {
        return steps == null || steps.isEmpty();
    }
}
