package com.example.mockplatform.dto;

/**
 * Display-only summary of one condition inside a Case, so the debug panel and the console can explain
 * <em>why</em> a variant answers. {@code kind} is {@code query} / {@code body} / {@code header} /
 * {@code ip}; {@code value} is truncated and blank when the condition only tests existence.
 */
public record MockClientConditionView(String kind, String field, String operator, String value) {
}
