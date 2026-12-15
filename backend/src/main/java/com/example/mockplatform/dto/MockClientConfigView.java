package com.example.mockplatform.dto;

import java.util.List;

/**
 * Read-only bootstrap config for the browser mock client / Vite plugin. Paths are literal rule
 * paths; patterns keep platform wildcard syntax ({@code *}, {@code **}, {@code {var}}).
 */
public record MockClientConfigView(
        boolean enabled,
        String projectCode,
        String envCode,
        List<String> paths,
        List<String> patterns) {
}
