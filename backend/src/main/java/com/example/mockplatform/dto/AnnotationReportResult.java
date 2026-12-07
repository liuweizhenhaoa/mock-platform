package com.example.mockplatform.dto;

public record AnnotationReportResult(
        int received,
        int created,
        int refreshed,
        int conflicts,
        int orphaned
) {
}
