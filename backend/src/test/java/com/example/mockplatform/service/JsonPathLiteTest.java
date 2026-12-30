package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 场景抽取用的极简 JSON 路径（backlog #2 / R23）：只认「点号字段 + 数字下标」，
 * 只返回标量；对象/数组/断裂/类型不符一律 empty，NULL 节点是空串。
 */
class JsonPathLiteTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private JsonNode parse(String json) throws Exception {
        return JSON.readTree(json);
    }

    @Test
    void readsScalarsThroughDotPaths() throws Exception {
        JsonNode root = parse("{\"data\":{\"order\":{\"id\":\"O-1\"}},\"flag\":true,\"n\":42}");
        assertThat(JsonPathLite.readScalar(root, "data.order.id")).isEqualTo(Optional.of("O-1"));
        assertThat(JsonPathLite.readScalar(root, "flag")).isEqualTo(Optional.of("true"));
        assertThat(JsonPathLite.readScalar(root, "n")).isEqualTo(Optional.of("42"));
    }

    @Test
    void readsThroughArrayIndexes() throws Exception {
        JsonNode root = parse("{\"items\":[{\"sku\":\"S-9\"},{\"sku\":\"S-10\"}]}");
        assertThat(JsonPathLite.readScalar(root, "items[0].sku")).isEqualTo(Optional.of("S-9"));
        assertThat(JsonPathLite.readScalar(root, "items[1].sku")).isEqualTo(Optional.of("S-10"));
        assertThat(JsonPathLite.readScalar(root, "items[2].sku")).isEmpty();
        // 下标直接指向标量数组元素
        JsonNode nums = parse("{\"list\":[7,8]}");
        assertThat(JsonPathLite.readScalar(nums, "list[1]")).isEqualTo(Optional.of("8"));
    }

    @Test
    void containersAreNotScalars() throws Exception {
        JsonNode root = parse("{\"obj\":{\"a\":1},\"arr\":[1],\"nul\":null}");
        assertThat(JsonPathLite.readScalar(root, "obj")).isEmpty();
        assertThat(JsonPathLite.readScalar(root, "arr")).isEmpty();
        // JSON null 是一个「有值的标量位」，取到空串而不是断裂
        assertThat(JsonPathLite.readScalar(root, "nul")).isEqualTo(Optional.of(""));
    }

    @Test
    void brokenPathsAndTypeMismatchesReturnEmpty() throws Exception {
        JsonNode root = parse("{\"data\":{\"id\":\"O-1\"},\"list\":[1,2]}");
        assertThat(JsonPathLite.readScalar(root, "data.missing")).isEmpty();
        assertThat(JsonPathLite.readScalar(root, "data.id.deeper")).isEmpty(); // 标量后再取字段
        assertThat(JsonPathLite.readScalar(root, "list.name")).isEmpty();     // 数组上取字段
        assertThat(JsonPathLite.readScalar(root, "")).isEmpty();
        assertThat(JsonPathLite.readScalar(null, "data.id")).isEmpty();
    }

    @Test
    void malformedSegmentShapesReturnEmpty() throws Exception {
        JsonNode root = parse("{\"a\":{\"b\":1}}");
        assertThat(JsonPathLite.readScalar(root, "a.")).isEmpty();   // 结尾多余的点
        assertThat(JsonPathLite.readScalar(root, "a..b")).isEmpty(); // 空段
        assertThat(JsonPathLite.readScalar(root, "a[x]")).isEmpty(); // 非数字下标
        assertThat(JsonPathLite.readScalar(root, "a[-1]")).isEmpty();
        assertThat(JsonPathLite.readScalar(root, "a[0")).isEmpty();  // 缺右括号
    }

    @Test
    void pathPatternAcceptsTheDocumentedGrammar() {
        assertThat(JsonPathLite.PATH_PATTERN.matcher("data.order.id").matches()).isTrue();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("items[0].sku").matches()).isTrue();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("_x-1").matches()).isTrue();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("9bad").matches()).isFalse();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("a..b").matches()).isFalse();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("a[x]").matches()).isFalse();
        assertThat(JsonPathLite.PATH_PATTERN.matcher("a[-1]").matches()).isFalse();
        // 长度上限是 MAX_PATH_LENGTH 单独把关（保存校验里），不是语法规则的一部分。
        assertThat(JsonPathLite.MAX_PATH_LENGTH).isEqualTo(256);
    }
}
