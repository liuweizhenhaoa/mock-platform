package com.example.mockplatform.service;

import com.example.mockplatform.entity.InvocationLog;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class LogCsvWriterTest {

    @Test
    void writesBomHeaderAndEscapesSpreadsheetHostileCells() {
        InvocationLog log = new InvocationLog();
        log.setType("HTTP");
        log.setTraceId("trace-1");
        log.setEnvironment("default");
        log.setTarget("GET /orders,a");
        log.setMatched(true);
        log.setRuleId(7L);
        log.setRuleName("say \"hi\"");
        log.setRuleVersionId(12L);
        log.setRuleVersion(3);
        log.setRuleOwner("local");
        log.setHttpMethod("GET");
        log.setRequestPath("/orders,a");
        log.setRequestSummary("=1+1");
        log.setResponseSummary("line1\nline2");
        log.setDurationMs(12);
        log.setCreatedAt(Instant.parse("2026-12-08T10:11:12Z"));

        String csv = new String(LogCsvWriter.write(java.util.List.of(log)), StandardCharsets.UTF_8);

        assertThat(csv).startsWith("\uFEFF时间,Trace ID");
        // 2026-12-08T10:11:12Z 固定按 Asia/Shanghai 输出，不随部署机时区变化。
        assertThat(csv).contains("2026-12-08 18:11:12,trace-1");
        assertThat(csv).contains("\"GET /orders,a\"");
        assertThat(csv).contains("\"say \"\"hi\"\"\"");
        assertThat(csv).contains("'=1+1");
        assertThat(csv).contains("\"line1\nline2\"");
        assertThat(csv).contains("trace-1,HTTP");
        assertThat(csv).contains("say \"\"hi\"\"\",12,3,local");
        assertThat(csv).contains(",12\r\n");
    }

    @Test
    void nullLogsProduceHeaderOnly() {
        String csv = new String(LogCsvWriter.write(null), StandardCharsets.UTF_8);

        assertThat(csv).isEqualTo("\uFEFF时间,Trace ID,类型,环境,目标,命中,规则 ID,规则名称,"
                + "规则版本ID,规则版本,规则所有者,"
                + "未命中原因,方法,路径,Query,请求摘要,响应摘要,耗时(ms)\r\n");
    }
}