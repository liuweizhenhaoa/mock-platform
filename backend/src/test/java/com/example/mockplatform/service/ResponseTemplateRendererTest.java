package com.example.mockplatform.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseTemplateRendererTest {

    private final ResponseTemplateRenderer renderer = new ResponseTemplateRenderer();

    @Test
    void rendersUuidNowIntAndSequenceTokens() {
        String rendered = renderer.render(
                "{\"id\":\"{{random.uuid}}\",\"n\":{{random.int:5:5}},\"t\":\"{{now}}\",\"s\":{{seq}}}");

        assertThat(rendered).doesNotContain("{{");
        Pattern uuid = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");
        Matcher matcher = uuid.matcher(rendered);
        assertThat(matcher.find()).isTrue();
        UUID.fromString(matcher.group(1));
        assertThat(rendered).contains("\"n\":5");
        Pattern now = Pattern.compile("\"t\":\"([^\"]+)\"");
        Matcher nowMatcher = now.matcher(rendered);
        assertThat(nowMatcher.find()).isTrue();
        Instant.parse(nowMatcher.group(1));
        Pattern seq = Pattern.compile("\"s\":(\\d+)");
        Matcher seqMatcher = seq.matcher(rendered);
        assertThat(seqMatcher.find()).isTrue();
        long first = Long.parseLong(seqMatcher.group(1));
        assertThat(first).isPositive();

        String second = renderer.render("{{seq}}");
        assertThat(Long.parseLong(second)).isEqualTo(first + 1);
    }

    @Test
    void randomIntStaysWithinInclusiveBoundsAndSupportsReversedRange() {
        for (int i = 0; i < 200; i++) {
            int value = Integer.parseInt(renderer.render("{{random.int:3:7}}"));
            assertThat(value).isBetween(3, 7);
            int reversed = Integer.parseInt(renderer.render("{{random.int:7:3}}"));
            assertThat(reversed).isBetween(3, 7);
        }
    }

    @Test
    void unknownOrMalformedTokensStayLiteral() {
        assertThat(renderer.render("{{unknown}}")).isEqualTo("{{unknown}}");
        assertThat(renderer.render("{{random.int:1}}")).isEqualTo("{{random.int:1}}");
        assertThat(renderer.render("{{random.int:a:b}}")).isEqualTo("{{random.int:a:b}}");
        assertThat(renderer.render("plain body")).isEqualTo("plain body");
        assertThat(renderer.render(null)).isNull();
    }

    @Test
    void whitespaceInsideTokenIsAccepted() {
        assertThat(renderer.render("{{ seq }}")).matches("\\d+");
        assertThat(renderer.render("{{ random.uuid }}")).matches("[0-9a-f-]{36}");
    }

    @Test
    void rendersRequestContextTokensCaseInsensitively() {
        Map<String, String> context = Map.of(
                "request.method", "GET",
                "request.path", "/users/42",
                "request.query.id", "42",
                "request.header.x-trace-id", "trace-1",
                "request.pathvar.id", "42",
                "request.body", "{\"name\":\"Ada\"}");

        String rendered = renderer.render(
                "{{request.method}} {{request.path}} {{request.query.id}} "
                        + "{{request.header.X-Trace-Id}} {{request.pathvar.id}} {{request.body}}",
                context);

        assertThat(rendered).isEqualTo(
                "GET /users/42 42 trace-1 42 {\"name\":\"Ada\"}");
    }

    @Test
    void missingRequestContextValueExpandsToEmptyAndNoContextKeepsLiteral() {
        assertThat(renderer.render("a{{request.query.missing}}b", Map.of()))
                .isEqualTo("ab");
        assertThat(renderer.render("{{request.method}}")).isEqualTo("{{request.method}}");
    }

    @Test
    void pathVariablesCaptureNamedSegmentsAndIgnoreWildcards() {
        assertThat(HttpMockService.pathVariables("/orders/{id}/items/{sku}", "/orders/9/items/A-1"))
                .containsEntry("id", "9")
                .containsEntry("sku", "A-1");
        assertThat(HttpMockService.pathVariables("/files/**/meta", "/files/a/b/meta"))
                .isEmpty();
        assertThat(HttpMockService.pathVariables("/orders/{id}", "/other/9")).isEmpty();
    }
}
