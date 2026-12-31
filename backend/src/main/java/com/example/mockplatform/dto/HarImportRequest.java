package com.example.mockplatform.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotNull;

/**
 * HAR 流量文件导入转规则草稿请求（R27）。
 *
 * <p>{@code har} 是浏览器 DevTools「Export HAR」产出的 JSON 对象（必须含 {@code log.entries}
 * 数组，单次最多 200 条）。预检与提交共用同一计划；规则一律默认停用，敏感值按值脱敏。</p>
 */
public record HarImportRequest(
        @NotNull Long environmentId,
        JsonNode har,
        String conflictStrategy) {
}
