package com.example.mockplatform.dto;

/**
 * One validation problem inside an import file. {@code file} is the JSON path, {@code rule}
 * is a human-readable rule/topic label when the problem belongs to one, and {@code field}
 * names the offending field.
 */
public record ImportError(String file, String rule, String field, String message) {
}
