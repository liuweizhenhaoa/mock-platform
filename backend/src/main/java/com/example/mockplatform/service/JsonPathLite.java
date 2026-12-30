package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 场景响应抽取用的极简 JSON 路径读取（backlog #2 / R23）。只支持「点号字段 + 数字下标」：
 * {@code data.order.id}、{@code items[0].sku}。刻意不做过滤/通配/表达式——抽取语义要一眼可审，
 * 复杂变换交给未来的动态脚本能力。校验口径 {@link #PATH_PATTERN} 与前端 scenarios.js 同构。
 */
public final class JsonPathLite {

    /** 合法抽取路径：段名以字母/下划线开头（允许 - . 之外的字母数字），可带 [数字] 下标，≤256 字符。 */
    public static final Pattern PATH_PATTERN =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_-]*(\\.[A-Za-z_][A-Za-z0-9_-]*|\\[\\d{1,6}\\])*");
    public static final int MAX_PATH_LENGTH = 256;

    private JsonPathLite() {
    }

    /**
     * 按路径读取一个**标量**（字符串/数字/布尔，含 NULL 节点返回空串文本）。对象、数组、路径断裂、
     * 类型不符一律 empty——抽取只接受能直接放进 {{var.x}} 的值，结构化取值留给后续形态。
     */
    public static Optional<String> readScalar(JsonNode root, String path) {
        if (root == null || path == null || path.isBlank()) {
            return Optional.empty();
        }
        JsonNode current = root;
        // 手写解析比正则分词更直观：逐段走「字段名」与「[下标]」。
        int i = 0;
        int n = path.length();
        while (i < n) {
            if (path.charAt(i) == '[') {
                int end = path.indexOf(']', i);
                if (end < 0) {
                    return Optional.empty();
                }
                String indexText = path.substring(i + 1, end);
                if (!indexText.matches("\\d{1,6}")) {
                    return Optional.empty();
                }
                int index = Integer.parseInt(indexText);
                if (!current.isArray() || index >= current.size()) {
                    return Optional.empty();
                }
                current = current.get(index);
                i = end + 1;
                if (i < n && path.charAt(i) == '.') {
                    i++;
                }
                continue;
            }
            int nextDot = path.indexOf('.', i);
            int nextBracket = path.indexOf('[', i);
            int segEnd = n;
            if (nextDot >= 0) {
                segEnd = Math.min(segEnd, nextDot);
            }
            if (nextBracket >= 0) {
                segEnd = Math.min(segEnd, nextBracket);
            }
            String field = path.substring(i, segEnd);
            if (!current.isObject() || !current.has(field)) {
                return Optional.empty();
            }
            current = current.get(field);
            i = segEnd;
            if (i < n && path.charAt(i) == '.') {
                i++;
                if (i >= n) {
                    return Optional.empty(); // 结尾多余的点
                }
            }
        }
        if (current == null || current.isContainerNode()) {
            return Optional.empty();
        }
        if (current.isNull()) {
            return Optional.of("");
        }
        return Optional.of(current.asText());
    }
}
