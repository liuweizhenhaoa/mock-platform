package com.example.mockplatform.dto;

import java.util.List;

/**
 * Preview of rolling back one applied batch update (批量加条件 / 批量改响应). Summaries are
 * human-readable so the wizard can show 「改前 / 现在」 per rule before the user confirms.
 *
 * <p>Per-row status: {@code RESTORABLE} (scope fields still differ from the snapshot),
 * {@code ALREADY_RESTORED} (current values already equal the pre-batch snapshot) or
 * {@code RULE_MISSING} (rule was deleted after the batch). {@code otherChangedFields} lists
 * fields outside the batch scope that were edited afterwards — rollback never touches those.</p>
 */
public record BatchUndoPreviewResponse(
        String batchId,
        String scope,
        int restorable,
        int alreadyRestored,
        int missing,
        List<Row> rows
) {
    public record Row(
            Long ruleId,
            String name,
            String status,
            String beforeSummary,
            String currentSummary,
            List<String> otherChangedFields
    ) {
    }
}
