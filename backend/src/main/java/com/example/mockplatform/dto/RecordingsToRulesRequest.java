package com.example.mockplatform.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * Converts a batch of recorded traffic into disabled mock rule drafts.
 *
 * <p>Exactly one source must be given: explicit {@code recordingIds} (console multi-select) or a
 * {@code selector} (path substring / method / recorded-at window / limit) that picks in bulk from
 * the environment's live recordings. {@code conflictStrategy} decides what happens when a rule
 * with the same method+path+target host already exists: {@code skip} (default, never touches
 * existing rules), {@code overwrite} (merge: replace only the response fields of the existing
 * rule) or {@code duplicate} (create an extra disabled draft next to it).
 */
public record RecordingsToRulesRequest(
        @NotNull Long environmentId,
        @Size(max = 200) List<Long> recordingIds,
        Selector selector,
        String conflictStrategy) {

    public record Selector(
            /** Case-insensitive substring of the recorded path. */
            String path,
            String method,
            Instant from,
            Instant to,
            /** Max newest recordings to take; default and cap 200. */
            Integer limit) {
    }
}
