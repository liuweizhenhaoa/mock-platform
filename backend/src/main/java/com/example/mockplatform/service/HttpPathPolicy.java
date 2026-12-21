package com.example.mockplatform.service;

import java.util.ArrayList;
import java.util.List;

/**
 * Path policy shared by normal rule writes and the batch Mock wizard.
 *
 * <p>A root-level wildcard ({@code /}, {@code /*}, {@code /**}, {@code /{id}}) swallows every
 * request on the site, so it is rejected everywhere with a readable rewrite suggestion. Paths
 * such as {@code /api/pay/**} remain valid: they only cover a concrete prefix.</p>
 */
public final class HttpPathPolicy {

    public static final int MAX_PREFIX_LENGTH = 200;

    private HttpPathPolicy() {
    }

    /** Trim + add a leading slash, then reject root catch-all patterns. */
    public static String normalizeRulePath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        String path = raw.trim();
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (isRootCatchAll(path)) {
            throw new IllegalArgumentException(rootCatchAllMessage(raw.trim()));
        }
        return path;
    }

    /**
     * Normalize a literal prefix used by "按路径前缀" batch generation. A trailing slash or a
     * trailing wildcard is stripped before appending {@code /**}; query/hash/whitespace and
     * embedded wildcards are rejected instead of guessed.
     */
    public static String normalizePrefix(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("路径前缀不能为空");
        }
        String original = raw.trim();
        if (original.contains("?") || original.contains("#")) {
            throw new IllegalArgumentException("路径前缀不能包含查询参数（?）或片段（#），请只填写路径部分");
        }
        if (original.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("路径前缀不能包含控制字符");
        }
        if (original.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("路径前缀不能包含空白字符");
        }
        String text = original.replaceAll("/+", "/");
        if (!text.startsWith("/")) {
            text = "/" + text;
        }
        text = stripTrailingSlashes(text);
        // Front-end normalizes /api/pay/**, /api/pay/* and /api/pay** down to the literal prefix;
        // do the same server-side so an explicit wildcard suffix is not mistaken for a root catch-all.
        while (true) {
            String before = text;
            if (text.endsWith("/**")) {
                text = text.substring(0, text.length() - 3);
            } else if (text.endsWith("/*")) {
                text = text.substring(0, text.length() - 2);
            } else if (text.endsWith("**")) {
                text = text.substring(0, text.length() - 2);
            }
            text = stripTrailingSlashes(text);
            if (text.equals(before)) {
                break;
            }
        }
        if (isRootCatchAll(text)) {
            throw new IllegalArgumentException(rootCatchAllMessage(original));
        }
        if (text.length() > MAX_PREFIX_LENGTH) {
            throw new IllegalArgumentException(
                    "路径前缀不能超过 " + MAX_PREFIX_LENGTH + " 个字符（当前 " + text.length() + " 个）");
        }
        String[] segments = text.substring(1).split("/");
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            if (segment.indexOf('*') >= 0 || segment.indexOf('{') >= 0 || segment.indexOf('}') >= 0) {
                throw new IllegalArgumentException(
                        "路径前缀只支持字面路径段，不支持通配符或占位符（如 * / {id}）；按接口生成请改用「选接口清单」");
            }
            if (segment.indexOf('\\') >= 0 || segment.indexOf('"') >= 0
                    || segment.indexOf('<') >= 0 || segment.indexOf('>') >= 0
                    || segment.indexOf('|') >= 0) {
                throw new IllegalArgumentException("路径前缀包含非法字符，请只填写接口的真实路径前缀");
            }
        }
        return text;
    }

    public static String wildcardPath(String normalizedPrefix) {
        return normalizedPrefix.endsWith("/")
                ? normalizedPrefix + "**"
                : normalizedPrefix + "/**";
    }

    public static boolean isRootCatchAll(String raw) {
        if (raw == null) {
            return false;
        }
        String path = raw.trim();
        if (path.isEmpty()) {
            return true;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        String first = null;
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                first = segment;
                break;
            }
        }
        if (first == null) {
            return true;
        }
        if ("*".equals(first) || "**".equals(first)) {
            return true;
        }
        return first.length() > 2 && first.startsWith("{") && first.endsWith("}");
    }

    public static boolean isWildcardPath(String path) {
        if (path == null) {
            return false;
        }
        for (String segment : path.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if ("*".equals(segment) || "**".equals(segment)) {
                return true;
            }
            if (segment.startsWith("{") && segment.endsWith("}")) {
                return true;
            }
        }
        return false;
    }

    private static String stripTrailingSlashes(String value) {
        int end = value.length();
        while (end > 1 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String rootCatchAllMessage(String raw) {
        return "不支持根级通配路径「" + raw + "」：会吞掉整站所有接口。"
                + "请改为具体前缀，例如 /api/** 或 /api/pay/**；想覆盖全部接口请用「从文档导入」。";
    }

    /** Human-readable rewrite hints for root catch-all errors. */
    public static List<String> rewriteSuggestions() {
        List<String> suggestions = new ArrayList<>();
        suggestions.add("改为 /api/**");
        suggestions.add("改为 /api/pay/**");
        return suggestions;
    }
}
