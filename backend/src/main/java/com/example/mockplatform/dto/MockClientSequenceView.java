package com.example.mockplatform.dto;

/**
 * Response-sequence summary of a Case. {@code steps} is how many responses the sequence can return
 * and {@code mode} is {@code last} / {@code loop} / {@code random}; the counter itself stays
 * server-side and in memory, so it is deliberately not reported here.
 */
public record MockClientSequenceView(int steps, String mode) {
}
