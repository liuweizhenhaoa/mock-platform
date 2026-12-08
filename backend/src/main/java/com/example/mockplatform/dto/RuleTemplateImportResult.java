package com.example.mockplatform.dto;

import java.util.List;

public record RuleTemplateImportResult(
        int created,
        int updated,
        List<String> notes
) {
}
