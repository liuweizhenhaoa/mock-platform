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
 */
public record MockClientConfigView(
        boolean enabled,
        String projectCode,
        String envCode,
        List<String> paths,
        List<String> patterns,
        String message) {

    public MockClientConfigView(boolean enabled, String projectCode, String envCode,
                                List<String> paths, List<String> patterns) {
        this(enabled, projectCode, envCode, paths, patterns, null);
    }
}
