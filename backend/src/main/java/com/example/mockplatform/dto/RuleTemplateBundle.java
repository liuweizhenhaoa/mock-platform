package com.example.mockplatform.dto;

import java.util.List;

/**
 * Portable template pack. Contains template names, resource types and configuration payloads
 * only; environment codes, expiry and credentials are intentionally excluded.
 */
public record RuleTemplateBundle(
        int schemaVersion,
        String exportedAt,
        String projectCode,
        List<TemplateData> templates
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public record TemplateData(
            String name,
            String resourceType,
            String payload
    ) {
    }
}
