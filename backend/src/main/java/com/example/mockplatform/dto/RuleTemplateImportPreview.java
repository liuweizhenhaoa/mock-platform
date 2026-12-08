package com.example.mockplatform.dto;

import java.util.List;

/**
 * Dry-run result for a template pack. Counts assume merge mode: existing (resourceType, name)
 * pairs are updated, everything else is created. Copy mode turns every entry into a create and
 * gives conflicting names a unique suffix.
 */
public record RuleTemplateImportPreview(
        int schemaVersion,
        int total,
        int create,
        int update,
        List<String> conflicts,
        boolean canImport
) {
}
