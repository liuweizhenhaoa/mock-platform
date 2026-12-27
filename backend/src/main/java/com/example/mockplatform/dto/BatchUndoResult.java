package com.example.mockplatform.dto;

import com.example.mockplatform.entity.HttpMockRule;

import java.util.List;

/** Result of an executed batch rollback: only in-scope fields go back to the pre-batch snapshot. */
public record BatchUndoResult(
        String batchId,
        String scope,
        int affected,
        int skippedMissing,
        List<HttpMockRule> rules
) {
}
