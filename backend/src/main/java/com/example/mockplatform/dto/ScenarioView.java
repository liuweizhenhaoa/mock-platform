package com.example.mockplatform.dto;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 场景读取视图（backlog #2 / R21）。{@code active} 由环境表的 {@code activeScenarioId} 现算；
 * 成员附带规则的当前状态（禁用/过期会如实呈现，运行时会跳过这类成员）。
 */
public record ScenarioView(
        Long id,
        Long projectId,
        Long environmentId,
        String name,
        String description,
        boolean active,
        List<Item> items,
        Map<String, Object> variables,
        String createdBy,
        Instant createdAt,
        Instant updatedAt) {

    public record Item(
            Long ruleId,
            String method,
            String path,
            String caseName,
            String ruleName,
            Boolean enabled,
            Boolean expired) {
    }
}
