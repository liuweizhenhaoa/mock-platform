package com.example.mockplatform.service;

import com.example.mockplatform.entity.ActivityEvent;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Audit export for the collaboration feed. Detail JSON is included so reviewers can see the
 * before/after payload, but is capped per row to keep a 10k-row download manageable.
 */
public final class ActivityCsvWriter {

    /** 导出时间统一按业务时区展示，避免导出文件随部署机默认时区漂移。 */
    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(DISPLAY_ZONE);
    private static final String[] HEADERS = {
            "时间", "操作人", "操作", "资源类型", "资源ID", "资源名称", "环境", "变更摘要", "详情"
    };
    private static final int DETAIL_LIMIT = 4_000;
    private static final String BOM = "\uFEFF";

    private ActivityCsvWriter() {
    }

    public static byte[] write(List<ActivityEvent> events) {
        StringBuilder builder = new StringBuilder(BOM);
        appendRow(builder, HEADERS);
        if (events != null) {
            for (ActivityEvent event : events) {
                if (event == null) {
                    continue;
                }
                appendRow(builder, new String[] {
                        event.getCreatedAt() == null ? "" : TIME.format(event.getCreatedAt()),
                        event.getActor(),
                        event.getAction(),
                        event.getResourceType(),
                        event.getResourceId() == null ? "" : String.valueOf(event.getResourceId()),
                        event.getResourceName(),
                        event.getEnvironmentCode(),
                        event.getSummary(),
                        truncate(event.getDetail())
                });
            }
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String truncate(String value) {
        if (value == null || value.length() <= DETAIL_LIMIT) {
            return value;
        }
        return value.substring(0, DETAIL_LIMIT) + "…";
    }

    private static void appendRow(StringBuilder builder, String[] values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(LogCsvWriter.escape(values[i]));
        }
        builder.append("\r\n");
    }
}