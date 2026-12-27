package com.example.mockplatform.dto;

import com.example.mockplatform.entity.HttpMockRule;

import java.util.List;
import java.util.Map;

/**
 * Result of batch condition/response updates; dryRun leaves the database unchanged.
 *
 * <p>{@code undoBatchId} is non-null only for an applied (non-dry-run) update: it pins the
 * pre-batch snapshot kept in the bounded in-process undo ledger so the wizard can offer
 * 「回滚这批改动」. It expires with the ledger entry (最近 20 批) or a backend restart.</p>
 */
public record BatchUpdateResult(
        int affected,
        List<HttpMockRule> rules,
        List<Map<String, Object>> shadowed,
        boolean dryRun,
        boolean mixedResponses,
        boolean replayed,
        String undoBatchId
) {
    public BatchUpdateResult(int affected, List<HttpMockRule> rules, List<Map<String, Object>> shadowed,
                             boolean dryRun, boolean mixedResponses, boolean replayed) {
        this(affected, rules, shadowed, dryRun, mixedResponses, replayed, null);
    }
}
