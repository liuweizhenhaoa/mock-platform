package com.example.mockplatform.dto;

import java.util.List;

/** Batch uploaded by an opted-in probe. Everything here is already redacted on the agent. */
public record AgentRecordingUpload(
        String projectCode,
        String environment,
        String agentId,
        List<AgentRecordingItem> records) {
}
