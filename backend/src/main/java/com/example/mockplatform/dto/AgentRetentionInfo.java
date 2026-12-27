package com.example.mockplatform.dto;

/**
 * 探针离线历史记录的自动清理口径（backlog #10 容量提示）：保留天数、清理开关与每日清理时点，
 * 供前端在探针页如实展示「历史会自动清到哪里」，避免用户误以为记录无限增长或凭空消失。
 */
public record AgentRetentionInfo(
        long retentionDays,
        boolean cleanupEnabled,
        String cleanupCron
) {
}
