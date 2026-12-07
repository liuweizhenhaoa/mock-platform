package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

public record ImportResult(
        Long projectId,
        String projectCode,
        String projectName,
        String mode,
        Map<String, ImportPreview.CategoryCounts> counts,
        List<String> notes,
        boolean agentTokenRegenerated,
        boolean requiresAgentReattach
) {
}
