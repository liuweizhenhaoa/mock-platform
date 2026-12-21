package com.example.mockplatform.dto;

import java.util.List;

/**
 * Read-only bootstrap config for the browser mock client / Vite plugin. Paths are literal rule
 * paths; patterns keep platform wildcard syntax ({@code *}, {@code **}, {@code {var}}).
 *
 * <p>{@code message} explains a disabled answer (unknown project/environment, production
 * environment, or an environment with no active rules). Unknown projects and environments answer
 * {@code enabled=false} instead of 404 so this unauthenticated endpoint cannot be used to
 * enumerate project codes.</p>
 *
 * <p>{@code interfaces} groups the same rules by {@code method + path} and lists their Cases, which is
 * what the SDK debug panel and the console's per-interface view read. It is additive: older clients
 * ignore it and keep using {@code paths} / {@code patterns}, and a production or unknown target answers
 * an empty list rather than omitting the field.</p>
 */
public record MockClientConfigView(
        boolean enabled,
        String projectCode,
        String envCode,
        List<String> paths,
        List<String> patterns,
        String message,
        List<MockClientInterfaceView> interfaces) {

    public MockClientConfigView {
        interfaces = interfaces == null ? List.of() : List.copyOf(interfaces);
    }

    /** Pre-{@code interfaces} shape, kept so disabled answers and older callers stay terse. */
    public MockClientConfigView(boolean enabled, String projectCode, String envCode,
                                List<String> paths, List<String> patterns, String message) {
        this(enabled, projectCode, envCode, paths, patterns, message, List.of());
    }

    public MockClientConfigView(boolean enabled, String projectCode, String envCode,
                                List<String> paths, List<String> patterns) {
        this(enabled, projectCode, envCode, paths, patterns, null, List.of());
    }
}
