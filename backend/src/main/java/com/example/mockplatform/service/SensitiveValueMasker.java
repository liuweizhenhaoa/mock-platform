package com.example.mockplatform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Value-pattern redaction applied when recorded traffic is converted into mock rules.
 *
 * <p>The recording pipeline already replaces credentials by <em>field name</em>
 * ({@code password}/{@code token}/Authorization...). This class adds the missing
 * <em>value pattern</em> layer: mainland phone numbers, 18-digit ID cards, Luhn-valid card
 * numbers, e-mails, JWTs and Bearer/Basic credentials are replaced with deterministic
 * placeholders like {@code <REDACTED:phone>} so that no plaintext sensitive value can ever be
 * persisted inside a generated rule. Placeholders are clearly fake, never re-matchable and
 * idempotent (running the masker twice changes nothing).
 *
 * <p>All methods are null/empty safe and never throw on malformed input: unparsable JSON falls
 * back to free-text redaction.
 */
public final class SensitiveValueMasker {

    /** Placeholder shape, e.g. {@code <REDACTED:phone>}. */
    public static final String PLACEHOLDER_PREFIX = "<REDACTED:";

    public static final List<String> KINDS = List.of("phone", "idcard", "card", "email", "jwt", "token", "key");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern ID_CARD = Pattern.compile(
            "(?<!\\d)\\d{6}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[0-9Xx](?!\\d)");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    /** 13-19 digit runs, optionally grouped by single spaces/dashes; must pass a Luhn check. */
    private static final Pattern CARD_CANDIDATE = Pattern.compile("(?<![\\d.-])\\d(?:[ -]?\\d){12,18}(?![\\d.-])");
    private static final Pattern EMAIL = Pattern.compile(
            "[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
    private static final Pattern JWT = Pattern.compile(
            "\\b[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\b");
    private static final Pattern CREDENTIAL_SCHEME = Pattern.compile(
            "(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{12,}");

    private static final List<String> HEADER_ALIASES = List.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie", "x-auth-token",
            "x-access-token", "api-key", "x-api-key");

    private SensitiveValueMasker() {
    }

    /** One aggregated redaction: which kind, how many hits, and which logical location. */
    public record Masking(String kind, int count, String where) {
    }

    /** Redacted text plus the aggregated hits, in first-seen order. */
    public record Result(String text, List<Masking> maskings) {
        public boolean hasMasking() {
            return !maskings.isEmpty();
        }
    }

    public static String placeholder(String kind) {
        return PLACEHOLDER_PREFIX + kind + ">";
    }

    /** True when the whole value equals a placeholder (idempotency / already-redacted checks). */
    public static boolean isPlaceholder(String value) {
        return value != null && value.startsWith(PLACEHOLDER_PREFIX) && value.endsWith(">");
    }

    /** True when a value (e.g. one path segment) is entirely a sensitive pattern. */
    public static boolean looksSensitiveValue(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String v = value.trim();
        return matchesEntirely(ID_CARD, v) || matchesEntirely(PHONE, v)
                || matchesEntirely(EMAIL, v) || isLuhnCard(v);
    }

    /**
     * Replaces whole phone/ID-card/card/e-mail path segments with the single-segment wildcard
     * {@code *}, keeping the rule functional while dropping the literal sensitive value.
     */
    public static Result maskPath(String path) {
        if (path == null || path.isEmpty()) {
            return new Result(path, List.of());
        }
        List<Hit> hits = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        String[] segments = path.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                sb.append('/');
            }
            String segment = segments[i];
            if (!segment.isEmpty() && looksSensitiveValue(segment)) {
                hits.add(new Hit(classify(segment), "path"));
                sb.append('*');
            } else {
                sb.append(segment);
            }
        }
        return new Result(sb.toString(), merge(hits));
    }

    /** Redacts a recorded body: JSON-aware walk first, free-text fallback. */
    public static Result maskBody(String body) {
        if (body == null || body.isBlank()) {
            return new Result(body == null ? "" : body, List.of());
        }
        String trimmed = body.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode root = MAPPER.readTree(trimmed);
                List<Hit> hits = new ArrayList<>();
                walk(root, "", hits);
                return new Result(MAPPER.writeValueAsString(root), merge(hits));
            } catch (Exception ignored) {
                // fall through to free-text redaction
            }
        }
        return maskText(body, "body");
    }

    /** Pattern-only redaction over arbitrary text (non-JSON bodies...). */
    public static Result maskText(String text, String where) {
        if (text == null || text.isEmpty()) {
            return new Result(text == null ? "" : text, List.of());
        }
        List<Hit> hits = new ArrayList<>();
        String result = redactPatterns(text, where, hits);
        return new Result(result, merge(hits));
    }

    /**
     * Drops response headers that would smuggle credentials or placeholders into the rule:
     * sensitive names, already-masked values, and values that match a credential pattern.
     * Removals are reported into {@code sink} as {@code header:<name>} locations.
     */
    public static Map<String, List<String>> filterHeaders(Map<String, List<String>> source,
                                                          List<Masking> sink) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (source == null) {
            return result;
        }
        List<Hit> hits = new ArrayList<>();
        source.forEach((name, values) -> {
            if (name == null || name.isBlank()) {
                return;
            }
            String where = "header:" + name;
            if (LogSanitizer.isSensitiveName(name) || HEADER_ALIASES.contains(name.toLowerCase(Locale.ROOT))) {
                hits.add(new Hit("key", where));
                return;
            }
            List<String> kept = new ArrayList<>();
            if (values != null) {
                for (String value : values) {
                    if (value == null) {
                        continue;
                    }
                    if (value.contains("***") || isPlaceholder(value.trim())) {
                        hits.add(new Hit("key", where));
                        continue;
                    }
                    int before = hits.size();
                    String masked = redactPatterns(value, where, hits);
                    if (!masked.equals(value)) {
                        if (hits.size() == before) {
                            hits.add(new Hit("token", where));
                        }
                        continue;
                    }
                    kept.add(value);
                }
            }
            if (!kept.isEmpty()) {
                result.put(name, kept);
            }
        });
        if (sink != null) {
            sink.addAll(merge(hits));
        }
        return result;
    }

    // ------------------------------------------------------------------ JSON walk

    private static void walk(JsonNode node, String path, List<Hit> hits) {
        if (node == null) {
            return;
        }
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            List<String> names = new ArrayList<>();
            object.fieldNames().forEachRemaining(names::add);
            for (String key : names) {
                JsonNode value = object.get(key);
                String childPath = path.isEmpty() ? key : path + "." + key;
                boolean alreadyMasked = value.isTextual()
                        && (isPlaceholder(value.asText()) || value.asText().contains("***"));
                if (LogSanitizer.isSensitiveName(key) && !value.isNull() && !alreadyMasked) {
                    object.put(key, placeholder("key"));
                    hits.add(new Hit("key", childPath));
                } else {
                    walkLeaf(object, key, value, childPath, hits);
                }
            }
            return;
        }
        if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode element = array.get(i);
                String childPath = path + "[" + i + "]";
                if (element.isTextual()) {
                    String masked = redactPatterns(element.asText(), childPath, hits);
                    if (!masked.equals(element.asText())) {
                        array.set(i, TextNode.valueOf(masked));
                    }
                } else if (element.isNumber() && looksSensitiveValue(element.asText())) {
                    String kind = classify(element.asText());
                    array.set(i, TextNode.valueOf(placeholder(kind)));
                    hits.add(new Hit(kind, childPath));
                } else {
                    walk(element, childPath, hits);
                }
            }
        }
    }

    private static void walkLeaf(ObjectNode parent, String key, JsonNode value,
                                 String path, List<Hit> hits) {
        if (value.isTextual()) {
            String text = value.asText();
            String masked = redactPatterns(text, path, hits);
            if (!masked.equals(text)) {
                parent.put(key, masked);
            }
            return;
        }
        if (value.isNumber() && looksSensitiveValue(value.asText())) {
            String kind = classify(value.asText());
            parent.put(key, placeholder(kind));
            hits.add(new Hit(kind, path));
            return;
        }
        walk(value, path, hits);
    }

    // ------------------------------------------------------------------ patterns

    private static String redactPatterns(String text, String where, List<Hit> hits) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = apply(ID_CARD, placeholder("idcard"), "idcard", where, text, hits);
        result = apply(PHONE, placeholder("phone"), "phone", where, result, hits);
        result = maskCards(where, result, hits);
        result = apply(EMAIL, placeholder("email"), "email", where, result, hits);
        result = apply(JWT, placeholder("jwt"), "jwt", where, result, hits);
        return apply(CREDENTIAL_SCHEME, "$1 " + placeholder("token"), "token", where, result, hits, true);
    }

    private static String apply(Pattern pattern, String replacement, String kind, String where,
                                String text, List<Hit> hits) {
        return apply(pattern, replacement, kind, where, text, hits, false);
    }

    private static String apply(Pattern pattern, String replacement, String kind, String where,
                                String text, List<Hit> hits, boolean groupAware) {
        Matcher matcher = pattern.matcher(text);
        StringBuilder sb = new StringBuilder();
        int found = 0;
        while (matcher.find()) {
            String replacementValue = groupAware
                    ? matcher.group(1) + " " + placeholder(kind)
                    : replacement;
            matcher.appendReplacement(sb, Matcher.quoteReplacement(replacementValue));
            found++;
        }
        matcher.appendTail(sb);
        for (int i = 0; i < found; i++) {
            hits.add(new Hit(kind, where));
        }
        return sb.toString();
    }

    private static String maskCards(String where, String text, List<Hit> hits) {
        Matcher matcher = CARD_CANDIDATE.matcher(text);
        StringBuilder sb = new StringBuilder();
        int found = 0;
        while (matcher.find()) {
            if (!isLuhnCard(matcher.group())) {
                continue;
            }
            matcher.appendReplacement(sb, Matcher.quoteReplacement(placeholder("card")));
            found++;
        }
        matcher.appendTail(sb);
        for (int i = 0; i < found; i++) {
            hits.add(new Hit("card", where));
        }
        return sb.toString();
    }

    private static boolean matchesEntirely(Pattern pattern, String value) {
        return pattern.matcher(value).matches();
    }

    /** Luhn check on 13-19 digits with optional single space/dash grouping. */
    private static boolean isLuhnCard(String raw) {
        String digits = raw.replace(" ", "").replace("-", "");
        if (digits.length() < 13 || digits.length() > 19) {
            return false;
        }
        for (int i = 0; i < digits.length(); i++) {
            if (!Character.isDigit(digits.charAt(i))) {
                return false;
            }
        }
        int sum = 0;
        boolean doubleIt = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (doubleIt) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            doubleIt = !doubleIt;
        }
        return sum % 10 == 0;
    }

    private static String classify(String value) {
        String v = value.trim();
        if (matchesEntirely(ID_CARD, v)) {
            return "idcard";
        }
        if (matchesEntirely(PHONE, v)) {
            return "phone";
        }
        if (matchesEntirely(EMAIL, v)) {
            return "email";
        }
        if (isLuhnCard(v)) {
            return "card";
        }
        return "token";
    }

    // ------------------------------------------------------------------ hit bookkeeping

    private static final class Hit {
        final String kind;
        final String where;
        int count = 1;

        Hit(String kind, String where) {
            this.kind = kind;
            this.where = where;
        }
    }

    private static List<Masking> merge(List<Hit> hits) {
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, Masking> order = new LinkedHashMap<>();
        for (Hit hit : hits) {
            String key = hit.kind + " " + hit.where;
            int[] c = counts.computeIfAbsent(key, k -> new int[]{0});
            c[0] += hit.count;
            order.putIfAbsent(key, new Masking(hit.kind, 0, hit.where));
        }
        List<Masking> rows = new ArrayList<>();
        for (Map.Entry<String, Masking> entry : order.entrySet()) {
            Masking masking = entry.getValue();
            rows.add(new Masking(masking.kind(), counts.get(entry.getKey())[0], masking.where()));
        }
        return List.copyOf(rows);
    }
}
