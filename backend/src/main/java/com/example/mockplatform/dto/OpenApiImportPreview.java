package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Dry-run result of importing HTTP mock rules from an OpenAPI 3.x / Swagger 2 document.
 *
 * <p>Every operation in the document produces exactly one row. {@code status} is one of
 * {@code new}, {@code conflict}, {@code unchanged} or {@code unsupported}. Rows that can be
 * written carry the generated rule so the UI can open it in the normal editor before importing.
 * {@code specHash} must be sent back on execute so the file cannot change between preview and
 * write.</p>
 */
public record OpenApiImportPreview(
        String specHash,
        String specVersion,
        String basePath,
        int totalOperations,
        Map<String, Integer> counts,
        List<String> warnings,
        List<Row> rows
) {
    public record Row(
            String key,
            String method,
            String path,
            String name,
            String status,
            String reason,
            Integer statusCode,
            String contentType,
            String sampleSource,
            String notes,
            boolean sampleTruncated,
            HttpRuleRequest rule
    ) {
    }
}
