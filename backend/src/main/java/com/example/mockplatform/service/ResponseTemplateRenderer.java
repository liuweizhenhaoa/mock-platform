package com.example.mockplatform.service;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Renders the minimal dynamic tokens supported inside a mock response body:
 *
 * <ul>
 *   <li>{@code {{random.uuid}}} – new UUID v4 string</li>
 *   <li>{@code {{random.int:a:b}}} – random integer in [a, b] (order is not important)</li>
 *   <li>{@code {{now}}} – current time as an ISO-8601 instant (UTC)</li>
 *   <li>{@code {{seq}}} – process-wide monotonically increasing counter starting at 1</li>
 * </ul>
 *
 * <p>Unknown tokens and malformed arguments are kept literally so a typo never silently turns
 * into an empty response. Tokens are rendered once per response, before the body is logged.</p>
 */
@Component
public class ResponseTemplateRenderer {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*\\}\\}");

    private final AtomicLong sequence = new AtomicLong();

    public String render(String template) {
        if (template == null || !template.contains("{{")) {
            return template;
        }
        Matcher matcher = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder(template.length() + 32);
        while (matcher.find()) {
            String token = matcher.group(1);
            String replacement = renderToken(token);
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    replacement == null ? matcher.group() : replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private String renderToken(String token) {
        if ("random.uuid".equals(token)) {
            return UUID.randomUUID().toString();
        }
        if ("now".equals(token)) {
            return Instant.now().toString();
        }
        if ("seq".equals(token)) {
            return String.valueOf(sequence.incrementAndGet());
        }
        if (token.startsWith("random.int:")) {
            return renderRandomInt(token);
        }
        return null;
    }

    private String renderRandomInt(String token) {
        String[] parts = token.split(":", -1);
        if (parts.length != 3) {
            return null;
        }
        try {
            int first = Integer.parseInt(parts[1].trim());
            int second = Integer.parseInt(parts[2].trim());
            int min = Math.min(first, second);
            int max = Math.max(first, second);
            if (min == max) {
                return String.valueOf(min);
            }
            // nextInt(bound) is exclusive and bound must be positive, so widen to long to keep
            // Integer.MAX_VALUE usable.
            return String.valueOf(ThreadLocalRandom.current().nextLong(min, (long) max + 1));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
