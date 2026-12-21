package com.example.mockplatform.dto;

import java.util.List;

/**
 * One frontend-addressable interface of an environment: the {@code method + path} pair the browser
 * calls, plus every Case (response variant) currently configured under it.
 *
 * <p>A Case is deliberately not a new backend entity — it is one existing HTTP mock rule.
 * {@code switchable} says whether the browser can select it with the SDK's internal
 * {@code X-Mock-Case} marker; a Case whose conditions are business fields (query/body/IP) is picked
 * by the caller's real request instead and cannot be clicked.</p>
 */
public record MockClientInterfaceView(
        String method,
        String path,
        String displayName,
        List<MockClientCaseView> cases) {
}
