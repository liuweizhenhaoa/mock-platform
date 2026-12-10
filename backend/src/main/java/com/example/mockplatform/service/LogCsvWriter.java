package com.example.mockplatform.service;

import com.example.mockplatform.entity.InvocationLog;

import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Renders invocation logs as spreadsheet-friendly CSV. Request/response bodies are deliberately
 * omitted: they may contain business payloads, while summaries already carry the useful context.
 *
 * <p>Cells that start with a spreadsheet formula marker are prefixed with a single quote so a
 * crafted target or rule name cannot execute as a formula when the file is opened in Excel.</p>
 */
public final class LogCsvWriter {

    /** 导出时间统一按业务时区展示，避免导出文件随部署机默认时区漂移。 */
    private static final ZoneId DISPLAY_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(DISPLAY_ZONE);
    private static final String[] HEADERS = {
            "时间", "Trace ID", "类型", "环境", "目标", "命中", "规则 ID", "规则名称",
            "规则版本ID", "规则版本", "规则所有者",
            "未命中原因", "方法", "路径", "Query", "请求摘要", "响应摘要", "耗时(ms)"
    };
    private static final String BOM = "\uFEFF";

    private LogCsvWriter() {
    }

    public static byte[] write(List<InvocationLog> logs) {
        StringBuilder builder = new StringBuilder(BOM);
        appendRow(builder, HEADERS);
        if (logs != null) {
            for (InvocationLog log : logs) {
                if (log == null) {
                    continue;
                }
                appendRow(builder, new String[] {
                        log.getCreatedAt() == null ? "" : TIME.format(log.getCreatedAt()),
                        log.getTraceId(),
                        log.getType(),
                        log.getEnvironment(),
                        log.getTarget(),
                        log.isMatched() ? "是" : "否",
                        log.getRuleId() == null ? "" : String.valueOf(log.getRuleId()),
                        log.getRuleName(),
                        log.getRuleVersionId() == null ? "" : String.valueOf(log.getRuleVersionId()),
                        log.getRuleVersion() == null ? "" : String.valueOf(log.getRuleVersion()),
                        log.getRuleOwner(),
                        log.getMissReason(),
                        log.getHttpMethod(),
                        log.getRequestPath(),
                        log.getRequestQuery(),
                        log.getRequestSummary(),
                        log.getResponseSummary(),
                        String.valueOf(log.getDurationMs())
                });
            }
        }
        return builder.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void appendRow(StringBuilder builder, String[] values) {
        for (int i = 0; i < values.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(escape(values[i]));
        }
        builder.append("\r\n");
    }

    static String escape(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String text = value;
        char first = text.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@'
                || first == '\t' || first == '\r') {
            text = "'" + text;
        }
        boolean quote = text.indexOf(',') >= 0 || text.indexOf('"') >= 0
                || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0;
        if (!quote) {
            return text;
        }
        return '"' + text.replace("\"", "\"\"") + '"';
    }
}