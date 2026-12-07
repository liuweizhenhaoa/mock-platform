package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * Dry-run result. Counts assume MERGE when the project code already exists; choosing COPY
 * imports the same file into a new project code, where every entry is a create.
 */
public record ImportPreview(
        String schemaVersion,
        String projectCode,
        String projectName,
        boolean projectExists,
        String suggestedCopyCode,
        Map<String, CategoryCounts> counts,
        List<String> conflicts,
        boolean canImport
) {
    public record CategoryCounts(int create, int update, int skip) {
    }
}
