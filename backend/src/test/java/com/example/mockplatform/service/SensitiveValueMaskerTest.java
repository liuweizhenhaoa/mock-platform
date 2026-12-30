package com.example.mockplatform.service;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 值级脱敏（backlog #1 / R24）：六类敏感模式 + 键名脱敏 + 路径段泛化 + 响应头过滤，
 * 并验证幂等（占位符 / 既有 *** 二次处理不变）。
 */
class SensitiveValueMaskerTest {

    @Test
    void masksEachPatternKindInFreeText() {
        SensitiveValueMasker.Result r = SensitiveValueMasker.maskText(
                "手机 13800138000，证件 110101199003072316，卡号 4111111111111111，邮箱 me@x.com",
                "body");
        assertThat(r.text())
                .isEqualTo("手机 <REDACTED:phone>，证件 <REDACTED:idcard>，卡号 <REDACTED:card>，邮箱 <REDACTED:email>")
                .doesNotContain("13800138000").doesNotContain("110101199003072316")
                .doesNotContain("4111111111111111").doesNotContain("me@x.com");
        assertThat(kinds(r)).contains("phone", "idcard", "card", "email");
        r.maskings().forEach(m -> assertThat(m.where()).isEqualTo("body"));
    }

    @Test
    void cardRequiresLuhnAndAllowsGrouping() {
        // 校验位不合法的 16 位数字保留原样，避免误伤订单号
        assertThat(SensitiveValueMasker.maskText("订单 4111111111111112 号", "body").text())
                .contains("4111111111111112");
        assertThat(SensitiveValueMasker.maskText("卡号 4111-1111-1111-1111 结束", "body").text())
                .isEqualTo("卡号 <REDACTED:card> 结束");
    }

    @Test
    void masksJwtAndCredentialSchemes() {
        String jwt = "header-header.payload-payload.signature-signature";
        SensitiveValueMasker.Result r = SensitiveValueMasker.maskText(
                "token=" + jwt + "; Authorization: Bearer abcdefghijklmnop", "body");
        assertThat(r.text()).contains("<REDACTED:jwt>").contains("Bearer <REDACTED:token>")
                .doesNotContain(jwt).doesNotContain("abcdefghijklmnop");
        assertThat(kinds(r)).contains("jwt", "token");
    }

    @Test
    void jsonWalkMasksKeyNamesNumbersAndNestedValuesIdempotently() {
        SensitiveValueMasker.Result r = SensitiveValueMasker.maskBody(
                "{\"password\":\"p@ss\",\"items\":[{\"mobile\":13800138000},"
                        + "{\"note\":\"<REDACTED:phone>\"},{\"cardno\":\"***\"}],"
                        + "\"top\":{\"user\":{\"email\":\"a@b.co\",\"name\":\"张三\"}}}");
        assertThat(r.text())
                .doesNotContain("13800138000").doesNotContain("a@b.co").doesNotContain("p@ss");
        assertThat(r.text()).contains("\"password\":\"<REDACTED:key>\"")
                .contains("\"mobile\":\"<REDACTED:phone>\"")
                .contains("\"email\":\"<REDACTED:email>\"")
                .contains("<REDACTED:phone>").contains("***")
                .contains("\"name\":\"张三\"");
        assertThat(kinds(r)).contains("key", "phone", "email");

        // 幂等：再跑一次不再产生新的脱敏，文本不变
        SensitiveValueMasker.Result second = SensitiveValueMasker.maskBody(r.text());
        assertThat(second.text()).isEqualTo(r.text());
        assertThat(second.maskings()).isEmpty();
    }

    @Test
    void unparsableJsonFallsBackToTextPatterns() {
        SensitiveValueMasker.Result r = SensitiveValueMasker.maskBody(
                "{ broken json, call 13800138000 now");
        assertThat(r.text()).contains("<REDACTED:phone>").doesNotContain("13800138000");
        assertThat(kinds(r)).contains("phone");
        // 空输入安全
        assertThat(SensitiveValueMasker.maskBody(null).text()).isEmpty();
        assertThat(SensitiveValueMasker.maskBody("  ").maskings()).isEmpty();
    }

    @Test
    void maskPathGeneralizesWholeSensitiveSegments() {
        SensitiveValueMasker.Result r = SensitiveValueMasker.maskPath(
                "/users/13800138000/cards/4111111111111111/inbox/a@b.co/id/110101199003072316");
        assertThat(r.text()).isEqualTo("/users/*/cards/*/inbox/*/id/*");
        assertThat(r.maskings()).allSatisfy(m -> assertThat(m.where()).isEqualTo("path"));
        assertThat(kinds(r)).contains("phone", "card", "email", "idcard");

        // 非整段命中不泛化（订单号里嵌数字是常态）
        assertThat(SensitiveValueMasker.maskPath("/orders/O-13800138000-x/detail").text())
                .isEqualTo("/orders/O-13800138000-x/detail");
        assertThat(SensitiveValueMasker.maskPath("/a/b").maskings()).isEmpty();
    }

    @Test
    void filterHeadersDropsSensitiveNamesAndPatternHits() {
        Map<String, List<String>> source = new LinkedHashMap<>();
        source.put("Authorization", List.of("Bearer abcdefghijklmnop"));
        source.put("Set-Cookie", List.of("session=xyz"));
        source.put("X-Trace", List.of("user 13800138000 called"));
        source.put("X-Masked", List.of("***"));
        source.put("X-Plain", List.of("hello"));
        List<SensitiveValueMasker.Masking> sink = new java.util.ArrayList<>();
        Map<String, List<String>> kept = SensitiveValueMasker.filterHeaders(source, sink);

        assertThat(kept).containsOnlyKeys("X-Plain");
        assertThat(kept.get("X-Plain")).containsExactly("hello");
        String where = sink.stream().map(SensitiveValueMasker.Masking::where)
                .reduce("", (a, b) -> a + " " + b);
        assertThat(where).contains("header:Authorization", "header:Set-Cookie", "header:X-Trace");
        assertThat(sink).noneMatch(m -> m.where().equals("header:X-Plain"));
    }

    @Test
    void helperPredicatesAreStable() {
        assertThat(SensitiveValueMasker.placeholder("phone")).isEqualTo("<REDACTED:phone>");
        assertThat(SensitiveValueMasker.isPlaceholder("<REDACTED:card>")).isTrue();
        assertThat(SensitiveValueMasker.isPlaceholder("13800138000")).isFalse();
        assertThat(SensitiveValueMasker.looksSensitiveValue("13800138000")).isTrue();
        assertThat(SensitiveValueMasker.looksSensitiveValue("110101199003072316")).isTrue();
        assertThat(SensitiveValueMasker.looksSensitiveValue("a@b.co")).isTrue();
        assertThat(SensitiveValueMasker.looksSensitiveValue("4111111111111111")).isTrue();
        assertThat(SensitiveValueMasker.looksSensitiveValue("O-9527")).isFalse();
        assertThat(SensitiveValueMasker.KINDS).contains("phone", "idcard", "card", "email",
                "jwt", "token", "key");
    }

    private String kinds(SensitiveValueMasker.Result result) {
        return String.join(" ", result.maskings().stream()
                .map(SensitiveValueMasker.Masking::kind).toList());
    }
}
