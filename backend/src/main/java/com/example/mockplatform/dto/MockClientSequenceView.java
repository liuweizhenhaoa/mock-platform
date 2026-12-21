package com.example.mockplatform.dto;

/**
 * Ordered-response summary of a Case. {@code steps} is how many responses the sequence plays through
 * and {@code mode} is {@code last} / {@code loop}; the counter itself stays server-side and in memory,
 * so it is deliberately not reported here.
 */
public record MockClientSequenceView(int steps, String mode) {
}
