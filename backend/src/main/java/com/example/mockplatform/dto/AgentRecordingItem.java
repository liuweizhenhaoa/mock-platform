package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

public record AgentRecordingItem(
        String method,
        String path,
        String query,
        String targetHost,
        Map<String, List<String>> requestHeaders,
        String requestBody,
        Boolean requestTruncated,
        Boolean requestSkipped,
        Integer status,
        Map<String, List<String>> responseHeaders,
        String responseBody,
        Boolean responseTruncated,
        Boolean responseSkipped,
        String contentType,
        Long durationMs,
        String recordedAt) {
}
