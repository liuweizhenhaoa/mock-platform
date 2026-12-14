package com.example.mockplatform.dto;

/** Switch plus the limits the probe and the platform enforce. */
public record RecordingSettingsView(
        boolean enabled,
        int maxBodyBytes,
        int maxEntries,
        long retentionSeconds) {
}
