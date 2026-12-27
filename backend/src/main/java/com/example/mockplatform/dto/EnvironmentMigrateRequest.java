package com.example.mockplatform.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Body for the one-shot environment migration. {@code dryRun} defaults to true: the preview tells
 * what would move and what deliberately stays behind (annotation / MQ / cache), and only an
 * explicit {@code dryRun=false} performs the move. The target never switches to production — a
 * production code is refused outright.
 */
public record EnvironmentMigrateRequest(
        @Size(max = 64)
        @Pattern(regexp = "[A-Za-z0-9_-]+", message = "must contain only letters, digits, '_' or '-'")
        String targetCode,
        @Size(max = 128) String name,
        Boolean dryRun
) {
}
