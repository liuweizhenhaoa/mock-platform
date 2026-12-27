package com.example.mockplatform.dto;

import java.util.List;

/**
 * One Case (response variant) of an interface, as the browser sees it.
 *
 * <ul>
 *   <li>{@code name} — the Case name. Non-null whenever the browser can refer to this variant at all.</li>
 *   <li>{@code switchable} — the rule carries the internal {@code X-Mock-Case} header condition, so
 *       {@code handle.setCase(name)} (or the debug panel) actually selects it. A rule that is picked by
 *       business query/body conditions is answered by the caller's real request instead and is listed
 *       but not clickable.</li>
 *   <li>{@code fallback} — the rule declares no conditions at all, so it answers whenever the interface
 *       is called without a matching Case.</li>
 * </ul>
 *
 * <p>{@code conditions} is a display-only summary (field/operator, never the response body). It exists
 * so the panel and the console can say <em>why</em> a variant was chosen instead of showing an opaque
 * rule list. Values are truncated; a sensitive header name is replaced by a placeholder.</p>
 *
 * <p>{@code fault} is the configured connection-level failure of this Case ({@code timeout} /
 * {@code reset}); null means the Case answers normally.</p>
 */
public record MockClientCaseView(
        String name,
        Long ruleId,
        int priority,
        boolean enabled,
        boolean fallback,
        boolean switchable,
        int statusCode,
        int delayMs,
        List<MockClientConditionView> conditions,
        MockClientSequenceView sequence,
        String fault) {
}
