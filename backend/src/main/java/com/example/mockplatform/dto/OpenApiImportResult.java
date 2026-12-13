package com.example.mockplatform.dto;

import java.util.List;

/**
 * Outcome of one OpenAPI import execution. All writes happen in a single transaction: any
 * error throws, the whole batch rolls back, and the UI receives {@code {code,message,errors[]}}.
 */
public record OpenApiImportResult(
        int created,
        int updated,
        int skipped,
        int unsupported,
        List<ImportError> errors,
        List<String> notes
) {
}
