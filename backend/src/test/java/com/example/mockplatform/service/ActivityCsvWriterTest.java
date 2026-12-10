package com.example.mockplatform.service;

import com.example.mockplatform.entity.ActivityEvent;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ActivityCsvWriterTest {

    @Test
    void writesBomHeaderAndEscapesCells() {
        ActivityEvent event = new ActivityEvent();
        event.setCreatedAt(Instant.parse("2026-01-02T03:04:05Z"));
        event.setActor("local");
        event.setAction(ActivityService.ACTION_CREATED);
        event.setResourceType("HTTP_RULE");
        event.setResourceId(7L);
        event.setResourceName("GET /orders,a");
        event.setEnvironmentCode("dev");
        event.setSummary("=SUM(A1) \"quoted\"");
        event.setDetail("{\"path\":\"/orders,a\"}");

        String csv = new String(ActivityCsvWriter.write(List.of(event)), StandardCharsets.UTF_8);

        assertThat(csv).startsWith("\uFEFF时间,操作人,操作");
        // 2026-01-02T03:04:05Z 固定按 Asia/Shanghai 输出，不随部署机时区变化。
        assertThat(csv).contains("2026-01-02 11:04:05,local");
        assertThat(csv).contains("\"GET /orders,a\"");
        assertThat(csv).contains("'=SUM(A1) \"\"quoted\"\"");
        assertThat(csv).contains("\"{\"\"path\"\":\"\"/orders,a\"\"}\"");
    }

    @Test
    void capsDetailAndHandlesEmptyInput() {
        ActivityEvent event = new ActivityEvent();
        event.setCreatedAt(Instant.now());
        event.setActor("local");
        event.setAction(ActivityService.ACTION_UPDATED);
        event.setResourceType("HTTP_RULE");
        event.setSummary("ok");
        event.setDetail("x".repeat(5_000));

        String csv = new String(ActivityCsvWriter.write(List.of(event)), StandardCharsets.UTF_8);
        assertThat(csv).contains("x".repeat(4_000) + "…");

        String empty = new String(ActivityCsvWriter.write(null), StandardCharsets.UTF_8);
        assertThat(empty.lines().count()).isEqualTo(1);
    }
}