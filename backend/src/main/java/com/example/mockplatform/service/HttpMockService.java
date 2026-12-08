package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.MockTokenAuth;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriUtils;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class HttpMockService {

    /**
     * Request bodies up to 1 MiB may participate in body matching. The reader keeps at most
     * one extra byte so an oversized body can be classified without buffering it all.
     */
    private static final int MAX_BODY_BYTES = 1024 * 1024;
    /**
     * When no rule inspects the body we only read enough for the 4KB invocation-log preview.
     * The extra byte lets the sanitizer append its truncation marker.
     */
    private static final int LOG_BODY_PROBE_BYTES = LogSanitizer.BODY_BYTE_LIMIT + 1;
    /** Diagnostics keep at most this many rules; enough to explain a miss without huge logs. */
    private static final int CANDIDATE_LIMIT = 10;
    private static final int DIAGNOSTIC_VALUE_LIMIT = 200;
    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*\"?([A-Za-z0-9._-]+)");

    private final ProjectRepository projectRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final LogService logService;
    private final JsonSupport jsonSupport;
    private final MockTokenAuth mockTokenAuth;
    private final ProjectService projectService;

    public HttpMockService(ProjectRepository projectRepository,
                           HttpMockRuleRepository ruleRepository,
                           LogService logService,
                           JsonSupport jsonSupport,
                           MockTokenAuth mockTokenAuth,
                           ProjectService projectService) {
        this.projectRepository = projectRepository;
        this.ruleRepository = ruleRepository;
        this.logService = logService;
        this.jsonSupport = jsonSupport;
        this.mockTokenAuth = mockTokenAuth;
        this.projectService = projectService;
    }

    public ResponseEntity<byte[]> handle(String projectCode, HttpServletRequest request) {
        long startedAt = System.nanoTime();
        String path = extractPath(request, projectCode);
        String queryString = request.getQueryString();
        String safeQuery = sanitizeQuery(queryString);
        String method = request.getMethod();
        String target = method + " " + path + (safeQuery == null || safeQuery.isBlank() ? "" : "?" + safeQuery);

        String headerToken = request.getHeader("X-Mock-Token");
        String paramToken = queryParameter(queryString, "token");
        // A form-encoded token can appear anywhere in the body, so keep the old full read for
        // that rare credential path. Everything else starts with the 4KB log preview.
        boolean formTokenPossible = headerToken == null && paramToken == null
                && mockTokenAuth.isRequired() && isFormContentType(request.getContentType());
        byte[] rawBody = readBody(request,
                formTokenPossible ? MAX_BODY_BYTES + 1 : LOG_BODY_PROBE_BYTES);
        BodyContext requestBody = new BodyContext(rawBody, jsonSupport);
        String headers = LogSanitizer.headers(request);
        String body = LogSanitizer.body(request.getContentType(), rawBody);

        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null);
            String traceId = logService.recordDetailed(null, null, "HTTP", target, false, null, null,
                    "PROJECT_NOT_FOUND", requestSummary(method, path, queryString), headers, body,
                    "404 project code '" + projectCode + "' not found", elapsedMsCeil(startedAt),
                    method, path, safeQuery, diagnostics);
            return error(HttpStatus.NOT_FOUND, Map.of(
                    "matched", false,
                    "message", "Project code '" + projectCode + "' not found"), traceId);
        }

        // X-Mock-Env only accepts the immutable environment code. A present but unknown code is
        // a hard 404 and must never silently fall back to the default environment. Resolve the
        // environment before the token gate so the token can be checked against its binding.
        String requestedEnvironment = trimToNull(request.getHeader("X-Mock-Env"));
        Environment environment;
        if (requestedEnvironment == null) {
            environment = projectService.ensureDefaultEnvironment(project.getId());
        } else {
            environment = projectService.findEnvironment(project.getId(), requestedEnvironment).orElse(null);
            if (environment == null) {
                String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                        requestBody, List.of(), null);
                String traceId = logService.recordDetailed(project.getId(), requestedEnvironment, "HTTP",
                        target, false, null, null, "ENV_NOT_FOUND",
                        requestSummary(method, path, queryString), headers, body,
                        "404 environment code '" + requestedEnvironment + "' not found",
                        elapsedMsCeil(startedAt), method, path, safeQuery, diagnostics);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("matched", false);
                payload.put("missReason", "ENV_NOT_FOUND");
                payload.put("environment", requestedEnvironment);
                payload.put("message", "Environment '" + requestedEnvironment + "' not found in project");
                payload.put("project", projectCode);
                return error(HttpStatus.NOT_FOUND, payload, traceId);
            }
        }
        String environmentCode = environment.getCode();

        if (paramToken == null) {
            paramToken = formParameter(rawBody, request.getContentType(), "token");
        }
        MockTokenAuth.Verification verification = mockTokenAuth.verify(
                project, environment, headerToken, paramToken);
        if (!verification.valid()) {
            String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                    requestBody, List.of(), null);
            String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP", target,
                    false, null, null, "MOCK_TOKEN_INVALID",
                    requestSummary(method, path, queryString), headers, body,
                    "401 invalid or missing X-Mock-Token for environment '" + environmentCode + "'",
                    elapsedMsCeil(startedAt), method, path, safeQuery, diagnostics);
            return error(HttpStatus.UNAUTHORIZED, Map.of(
                    "matched", false,
                    "message", "Invalid or missing X-Mock-Token"), traceId);
        }
        String tokenMode = mockTokenAuth.isRequired() ? verification.mode() : null;
        if (verification.legacyProjectToken()) {
            log.warn("Deprecated project-level mock token used for project {}; it is accepted only "
                            + "for default environment '{}'. Migrate to the environment token.",
                    project.getCode(), environmentCode);
        }

        List<HttpMockRule> rules = ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(
                        project.getId(), environment.getId());
        // Expired rules stop matching immediately, even before the scheduler flips their state.
        Instant now = Instant.now();
        rules = rules.stream()
                .filter(rule -> rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now))
                .toList();
        rules = orderBySpecificity(rules);

        // The 4KB prefix is enough for logging and body-less rules. Only fetch the rest when a
        // rule actually inspects the body, which keeps large payloads out of memory otherwise.
        if (rules.stream().anyMatch(rule -> bodySpecificity(rule) > 0)
                && mayHaveUnreadBody(request, rawBody)) {
            rawBody = readRemainingBody(request, rawBody, MAX_BODY_BYTES + 1);
            requestBody = new BodyContext(rawBody, jsonSupport);
            body = LogSanitizer.body(request.getContentType(), rawBody);
        }

        String missReason = "NO_RULE";
        for (HttpMockRule rule : rules) {
            if (matches(rule, request, path, requestBody)) {
                String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                        requestBody, rules, rule, tokenMode);
                return respond(project, environmentCode, rule, request, method, path, queryString,
                        headers, body, startedAt, diagnostics, tokenMode);
            }
            String reason = missReasonFor(rule, request, path, requestBody);
            if ("NO_RULE".equals(missReason) && reason != null) {
                missReason = reason;
            }
        }

        String diagnostics = buildDiagnostics(method, path, sanitizeQuery(queryString), request,
                requestBody, rules, null, tokenMode);
        String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP", target, false,
                null, null, missReason,
                requestSummary(method, path, queryString), headers, body,
                "404 No mock rule matched", elapsedMsCeil(startedAt),
                method, path, safeQuery, diagnostics);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("matched", false);
        payload.put("missReason", missReason);
        payload.put("environment", environmentCode);
        payload.put("message", "No mock rule matched this request");
        payload.put("project", projectCode);
        payload.put("method", method);
        payload.put("path", path);
        payload.put("traceId", traceId);
        return error(HttpStatus.NOT_FOUND, payload, traceId, tokenMode);
    }

    private ResponseEntity<byte[]> respond(Project project, String environmentCode, HttpMockRule rule,
                                           HttpServletRequest request,
                                           String method, String path, String queryString,
                                           String headers, String body, long startedAt,
                                           String diagnostics, String tokenMode) {
        try {
            if (rule.getDelayMs() > 0) {
                Thread.sleep(rule.getDelayMs());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                    method + " " + path, false, rule.getId(), rule.getName(), "DELAY_INTERRUPTED",
                    requestSummary(method, path, queryString), headers, body,
                    "500 mock delay interrupted", elapsedMsCeil(startedAt),
                    method, path, sanitizeQuery(queryString), diagnostics);
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    Map.of("matched", false, "message", "Mock delay interrupted"), traceId, tokenMode);
        }

        String responseBody = rule.getResponseBody() == null ? "" : rule.getResponseBody();
        HttpHeaders responseHeaders = new HttpHeaders();
        // Custom headers first; Content-Type and platform headers below always win.
        ResponseHeaderPolicy.apply(responseHeaders, rule.getResponseHeaders());
        try {
            responseHeaders.setContentType(MediaType.parseMediaType(rule.getContentType()));
        } catch (IllegalArgumentException e) {
            responseHeaders.setContentType(MediaType.APPLICATION_JSON);
        }
        responseHeaders.set("X-Mock-Rule-Id", String.valueOf(rule.getId()));
        responseHeaders.set("X-Mock-Delay-Ms", String.valueOf(rule.getDelayMs()));
        applyTokenHeaders(responseHeaders, tokenMode);

        String traceId = logService.recordDetailed(project.getId(), environmentCode, "HTTP",
                method + " " + path, true, rule.getId(), rule.getName(), null,
                requestSummary(method, path, queryString), headers, body,
                rule.getStatusCode() + " " + snippet(responseBody), elapsedMsCeil(startedAt),
                method, path, sanitizeQuery(queryString), diagnostics);
        responseHeaders.set("X-Mock-Trace-Id", traceId);

        return ResponseEntity.status(rule.getStatusCode())
                .headers(responseHeaders)
                .body(responseBody.getBytes(StandardCharsets.UTF_8));
    }

    private boolean matches(HttpMockRule rule, HttpServletRequest request, String path, BodyContext body) {
        return methodMatches(rule, request) && pathMatches(rule.getPath(), path)
                && headersMatch(rule, request) && queryMatch(rule, request)
                && bodyMatch(rule, body) == BodyMatch.MATCH;
    }

    private String missReasonFor(HttpMockRule rule, HttpServletRequest request, String path, BodyContext body) {
        if (!methodMatches(rule, request) || !pathMatches(rule.getPath(), path)) {
            return null;
        }
        if (!headersMatch(rule, request)) {
            return "HEADERS_MISMATCH";
        }
        if (!queryMatch(rule, request)) {
            return "QUERY_MISMATCH";
        }
        return switch (bodyMatch(rule, body)) {
            case MISMATCH -> "BODY_MISMATCH";
            case INVALID -> "BODY_INVALID";
            case TOO_LARGE -> "BODY_TOO_LARGE";
            case MATCH -> null;
        };
    }

    /**
     * Deterministic selection order for enabled rules:
     * priority desc, body match present, more header/query conditions, more literal path
     * segments, fewer wildcard segments, then id asc. This prevents a broad rule with the
     * same priority from shadowing a more specific body rule.
     */
    private List<HttpMockRule> orderBySpecificity(List<HttpMockRule> source) {
        List<HttpMockRule> ordered = new ArrayList<>(source);
        ordered.sort(Comparator
                .comparingInt(HttpMockRule::getPriority).reversed()
                .thenComparing(Comparator.comparingInt(this::bodySpecificity).reversed())
                .thenComparing(Comparator.comparingInt(this::conditionSpecificity).reversed())
                .thenComparing(Comparator.comparingInt(this::literalPathSegments).reversed())
                .thenComparingInt(this::wildcardSegments)
                .thenComparing(HttpMockRule::getId, Comparator.nullsLast(Long::compareTo)));
        return ordered;
    }

    private int bodySpecificity(HttpMockRule rule) {
        return "NONE".equalsIgnoreCase(rule.getBodyMatchType()) ? 0 : 1;
    }

    private int conditionSpecificity(HttpMockRule rule) {
        return jsonSupport.readStringMap(rule.getMatchHeaders()).size()
                + jsonSupport.readStringMap(rule.getMatchQuery()).size();
    }

    private int literalPathSegments(HttpMockRule rule) {
        int literal = 0;
        for (String segment : rule.getPath().split("/", -1)) {
            if (!segment.isEmpty() && !isWildcardSegment(segment)) {
                literal++;
            }
        }
        return literal;
    }

    private int wildcardSegments(HttpMockRule rule) {
        int wildcard = 0;
        for (String segment : rule.getPath().split("/", -1)) {
            if (isWildcardSegment(segment)) {
                wildcard++;
            }
        }
        return wildcard;
    }

    private boolean isWildcardSegment(String segment) {
        return "*".equals(segment) || "**".equals(segment)
                || (segment.startsWith("{") && segment.endsWith("}"));
    }

    private BodyMatch bodyMatch(HttpMockRule rule, BodyContext body) {
        String type = rule.getBodyMatchType() == null ? "NONE"
                : rule.getBodyMatchType().trim().toUpperCase(Locale.ROOT);
        if ("NONE".equals(type) || type.isEmpty()) {
            return BodyMatch.MATCH;
        }
        if (body.tooLarge) {
            return BodyMatch.TOO_LARGE;
        }
        String expectedText = rule.getBodyMatchValue();
        if (expectedText == null) {
            return BodyMatch.MISMATCH;
        }
        return switch (type) {
            case "EXACT" -> expectedText.equals(body.text) ? BodyMatch.MATCH : BodyMatch.MISMATCH;
            case "CONTAINS" -> !expectedText.isEmpty() && body.text.contains(expectedText)
                    ? BodyMatch.MATCH : BodyMatch.MISMATCH;
            case "JSON" -> jsonMatch(expectedText, body);
            default -> BodyMatch.MATCH;
        };
    }

    private BodyMatch jsonMatch(String expectedJson, BodyContext body) {
        JsonNode actual = body.json();
        if (actual == null) {
            return BodyMatch.INVALID;
        }
        JsonNode expected = jsonSupport.readTreeStrictOrNull(expectedJson);
        if (expected == null) {
            return BodyMatch.MISMATCH;
        }
        return jsonSubset(expected, actual) ? BodyMatch.MATCH : BodyMatch.MISMATCH;
    }

    /**
     * Subset rule for JSON body matching. Objects: every expected field must exist and
     * match; extra fields are allowed. Arrays: same length and index-by-index match.
     * Scalars: same JSON type and value (numbers compared numerically).
     */
    private boolean jsonSubset(JsonNode expected, JsonNode actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.isObject()) {
            if (!actual.isObject()) {
                return false;
            }
            var fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                JsonNode actualField = actual.get(field.getKey());
                if (actualField == null || !jsonSubset(field.getValue(), actualField)) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isArray()) {
            if (!actual.isArray() || expected.size() != actual.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!jsonSubset(expected.get(i), actual.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (expected.isNumber() && actual.isNumber()) {
            return expected.decimalValue().compareTo(actual.decimalValue()) == 0;
        }
        return expected.equals(actual);
    }

    private boolean methodMatches(HttpMockRule rule, HttpServletRequest request) {
        String method = rule.getMethod();
        return "ANY".equalsIgnoreCase(method) || method.equalsIgnoreCase(request.getMethod());
    }

    private boolean headersMatch(HttpMockRule rule, HttpServletRequest request) {
        for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
            String actual = request.getHeader(entry.getKey());
            if (actual == null) {
                return false;
            }
            if (!"*".equals(entry.getValue())
                    && !actual.toLowerCase().contains(entry.getValue().toLowerCase())) {
                return false;
            }
        }
        return true;
    }

    private boolean queryMatch(HttpMockRule rule, HttpServletRequest request) {
        for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchQuery()).entrySet()) {
            String[] values = request.getParameterValues(entry.getKey());
            if (values == null) {
                return false;
            }
            if ("*".equals(entry.getValue())) {
                continue;
            }
            boolean anyMatch = false;
            for (String value : values) {
                if (value.equalsIgnoreCase(entry.getValue())) {
                    anyMatch = true;
                    break;
                }
            }
            if (!anyMatch) {
                return false;
            }
        }
        return true;
    }

    static boolean pathMatches(String pattern, String path) {
        if (pattern == null) {
            return false;
        }
        String normalized = pattern.endsWith("/") && pattern.length() > 1
                ? pattern.substring(0, pattern.length() - 1) : pattern;
        if (normalized.equals(path)) {
            return true;
        }
        String[] patternSegments = normalized.split("/", -1);
        String[] pathSegments = path.split("/", -1);
        return matchSegments(patternSegments, 0, pathSegments, 0);
    }

    private static boolean matchSegments(String[] pattern, int pi, String[] path, int si) {
        if (pi == pattern.length) {
            return si == path.length;
        }
        String segment = pattern[pi];
        if ("**".equals(segment)) {
            for (int skip = si; skip <= path.length; skip++) {
                if (matchSegments(pattern, pi + 1, path, skip)) {
                    return true;
                }
            }
            return false;
        }
        if (si >= path.length) {
            return false;
        }
        boolean segmentMatches = (segment.startsWith("{") && segment.endsWith("}"))
                || "*".equals(segment)
                || segment.equals(path[si]);
        return segmentMatches && matchSegments(pattern, pi + 1, path, si + 1);
    }

    private String extractPath(HttpServletRequest request, String projectCode) {
        String prefix = request.getContextPath() + "/mock/" + projectCode;
        String uri = request.getRequestURI();
        String raw = uri.startsWith(prefix) ? uri.substring(prefix.length()) : "/";
        if (raw.isEmpty()) {
            raw = "/";
        }
        return UriUtils.decode(raw, StandardCharsets.UTF_8);
    }

    private byte[] readBody(HttpServletRequest request, int limit) {
        if (request.getContentLengthLong() == 0) {
            return new byte[0];
        }
        try {
            // One extra byte distinguishes "exactly at the limit" from "over the limit".
            return request.getInputStream().readNBytes(limit);
        } catch (IOException e) {
            log.debug("Unable to read mock request body: {}", e.getMessage());
            return new byte[0];
        }
    }

    private boolean mayHaveUnreadBody(HttpServletRequest request, byte[] prefix) {
        long declared = request.getContentLengthLong();
        return declared < 0 || prefix.length < Math.min(declared, (long) MAX_BODY_BYTES + 1);
    }

    /** Appends the rest of a partially read request body, capped at the matching limit. */
    private byte[] readRemainingBody(HttpServletRequest request, byte[] prefix, int limit) {
        if (prefix.length >= limit
                || request.getContentLengthLong() >= 0
                && prefix.length >= Math.min(request.getContentLengthLong(), (long) limit)) {
            return prefix;
        }
        try {
            byte[] tail = request.getInputStream().readNBytes(limit - prefix.length);
            if (tail.length == 0) {
                return prefix;
            }
            byte[] combined = Arrays.copyOf(prefix, prefix.length + tail.length);
            System.arraycopy(tail, 0, combined, prefix.length, tail.length);
            return combined;
        } catch (IOException e) {
            log.debug("Unable to read the rest of the mock request body: {}", e.getMessage());
            return prefix;
        }
    }

    private enum BodyMatch {
        MATCH, MISMATCH, INVALID, TOO_LARGE
    }

    private static final class BodyContext {
        private final String text;
        private final boolean tooLarge;
        private final JsonSupport jsonSupport;
        private JsonNode parsedJson;
        private boolean jsonParsed;

        private BodyContext(byte[] rawBody, JsonSupport jsonSupport) {
            this.tooLarge = rawBody.length > MAX_BODY_BYTES;
            this.text = tooLarge ? null : new String(rawBody, StandardCharsets.UTF_8);
            this.jsonSupport = jsonSupport;
        }

        private JsonNode json() {
            if (tooLarge || jsonParsed) {
                return parsedJson;
            }
            jsonParsed = true;
            parsedJson = jsonSupport.readTreeStrictOrNull(text);
            return parsedJson;
        }
    }

    private String requestSummary(String method, String path, String queryString) {
        StringBuilder sb = new StringBuilder();
        sb.append(method).append(' ').append(path);
        String safeQuery = sanitizeQuery(queryString);
        if (safeQuery != null && !safeQuery.isBlank()) {
            sb.append('?').append(safeQuery);
        }
        return sb.toString();
    }

    /**
     * Tokens may be passed as ?token=... for /mock/**. Diagnostics must never store
     * usable credentials, so sensitive query values are replaced before logging.
     */
    private String sanitizeQuery(String queryString) {
        if (queryString == null || queryString.isBlank()) {
            return queryString;
        }
        StringBuilder out = new StringBuilder(queryString.length());
        String[] pairs = queryString.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String pair = pairs[i];
            if (i > 0) {
                out.append('&');
            }
            int eq = pair.indexOf('=');
            String rawKey = eq < 0 ? pair : pair.substring(0, eq);
            String key = decode(rawKey);
            if (isSensitiveQueryKey(key)) {
                out.append(rawKey).append("=***");
            } else {
                out.append(pair);
            }
        }
        return out.toString();
    }

    private boolean isSensitiveQueryKey(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(java.util.Locale.ROOT).replace("-", "").replace("_", "");
        return normalized.equals("token")
                || normalized.equals("accesstoken")
                || normalized.equals("refreshtoken")
                || normalized.equals("agenttoken")
                || normalized.equals("mocktoken")
                || normalized.equals("password")
                || normalized.equals("passwd")
                || normalized.equals("secret")
                || normalized.equals("clientsecret")
                || normalized.equals("apikey");
    }

    private String queryParameter(String queryString, String name) {
        if (queryString == null || queryString.isBlank()) {
            return null;
        }
        for (String pair : queryString.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (name.equals(decode(key))) {
                return eq < 0 ? "" : decode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    private String formParameter(byte[] body, String contentType, String name) {
        if (body.length == 0 || !isFormContentType(contentType)) {
            return null;
        }
        String text = new String(body, charsetOf(contentType));
        for (String pair : text.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (name.equals(decode(key))) {
                return eq < 0 ? "" : decode(pair.substring(eq + 1));
            }
        }
        return null;
    }

    private boolean isFormContentType(String contentType) {
        return contentType != null
                && contentType.toLowerCase(Locale.ROOT)
                .startsWith("application/x-www-form-urlencoded");
    }

    private String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return value;
        }
    }

    private Charset charsetOf(String contentType) {
        Matcher matcher = CHARSET.matcher(contentType);
        if (matcher.find()) {
            try {
                return Charset.forName(matcher.group(1));
            } catch (Exception ignored) {
                // fall through
            }
        }
        return StandardCharsets.UTF_8;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String snippet(String body) {
        if (body == null) {
            return null;
        }
        return body.length() <= 1000 ? body : body.substring(0, 1000) + "...[truncated]";
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }

    /**
     * Explains why a request did or did not match: every candidate rule (same environment,
     * already ordered by specificity) and each condition it failed. Stored on the log so the UI
     * can show more than a single HEADERS_MISMATCH code.
     */
    private String buildDiagnostics(String method, String path, String sanitizedQuery,
                                    HttpServletRequest request, BodyContext body,
                                    List<HttpMockRule> rules, HttpMockRule matchedRule) {
        return buildDiagnostics(method, path, sanitizedQuery, request, body, rules, matchedRule, null);
    }

    private String buildDiagnostics(String method, String path, String sanitizedQuery,
                                    HttpServletRequest request, BodyContext body,
                                    List<HttpMockRule> rules, HttpMockRule matchedRule,
                                    String tokenMode) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("method", method);
        root.put("path", path);
        if (sanitizedQuery != null && !sanitizedQuery.isBlank()) {
            root.put("query", sanitizedQuery);
        }
        if (tokenMode != null) {
            root.put("tokenMode", tokenMode);
            if ("LEGACY_PROJECT_DEFAULT_ENV".equals(tokenMode)) {
                root.put("tokenDeprecated", true);
            }
        }
        root.put("totalRules", rules.size());
        List<Map<String, Object>> candidates = new ArrayList<>();
        int limit = Math.min(rules.size(), CANDIDATE_LIMIT);
        for (int i = 0; i < limit; i++) {
            HttpMockRule rule = rules.get(i);
            List<Map<String, Object>> failures = new ArrayList<>();
            if (!methodMatches(rule, request)) {
                failures.add(condition("METHOD", "method", rule.getMethod(), request.getMethod(),
                        "请求方法与规则不匹配"));
            }
            if (!pathMatches(rule.getPath(), path)) {
                failures.add(condition("PATH", "path", rule.getPath(), path,
                        "请求路径与规则不匹配"));
            }
            for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchHeaders()).entrySet()) {
                String actual = request.getHeader(entry.getKey());
                if (actual == null) {
                    failures.add(condition("HEADER", entry.getKey(), entry.getValue(), null,
                            "缺少请求头 " + entry.getKey()));
                } else if (!"*".equals(entry.getValue())
                        && !actual.toLowerCase().contains(entry.getValue().toLowerCase())) {
                    failures.add(condition("HEADER", entry.getKey(), entry.getValue(), actual,
                            "请求头 " + entry.getKey() + " 不等于/不包含期望值"));
                }
            }
            for (Map.Entry<String, String> entry : jsonSupport.readStringMap(rule.getMatchQuery()).entrySet()) {
                String[] values = request.getParameterValues(entry.getKey());
                if (values == null) {
                    failures.add(condition("QUERY", entry.getKey(), entry.getValue(), null,
                            "缺少查询参数 " + entry.getKey()));
                } else if (!"*".equals(entry.getValue())) {
                    boolean any = false;
                    for (String value : values) {
                        if (value.equalsIgnoreCase(entry.getValue())) {
                            any = true;
                            break;
                        }
                    }
                    if (!any) {
                        failures.add(condition("QUERY", entry.getKey(), entry.getValue(),
                                String.join(",", values), "查询参数 " + entry.getKey() + " 不匹配"));
                    }
                }
            }
            BodyMatch bodyMatch = bodyMatch(rule, body);
            if (bodyMatch != BodyMatch.MATCH) {
                String message = switch (bodyMatch) {
                    case INVALID -> "规则要求请求体是合法 JSON，但实际请求体不是";
                    case TOO_LARGE -> "请求体超过 1MB 匹配上限";
                    default -> "请求体与规则不匹配";
                };
                failures.add(condition("BODY", rule.getBodyMatchType(),
                        snippet(rule.getBodyMatchValue()), snippet(body.text), message));
            }
            Map<String, Object> candidate = new LinkedHashMap<>();
            candidate.put("ruleId", rule.getId());
            candidate.put("ruleName", rule.getName());
            candidate.put("method", rule.getMethod());
            candidate.put("path", rule.getPath());
            candidate.put("priority", rule.getPriority());
            candidate.put("matched", matchedRule != null && matchedRule.getId().equals(rule.getId()));
            candidate.put("failedConditions", failures);
            candidates.add(candidate);
        }
        root.put("candidates", candidates);
        if (matchedRule != null) {
            root.put("matchedRuleId", matchedRule.getId());
        }
        try {
            return jsonSupport.write(root);
        } catch (RuntimeException e) {
            log.debug("Unable to serialize HTTP diagnostics: {}", e.getMessage());
            return null;
        }
    }

    private Map<String, Object> condition(String type, String key, String expected, String actual,
                                          String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        if (key != null) {
            item.put("key", key);
        }
        item.put("expected", snippet(expected));
        item.put("actual", snippet(actual));
        item.put("message", message);
        return item;
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload) {
        return error(status, payload, null);
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload, String traceId) {
        return error(status, payload, traceId, null);
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload, String traceId,
                                         String tokenMode) {
        byte[] body;
        try {
            body = jsonSupport.write(payload).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            log.warn("Unable to serialize mock error body", e);
            body = "{\"matched\":false}".getBytes(StandardCharsets.UTF_8);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (traceId != null) {
            headers.set("X-Mock-Trace-Id", traceId);
        }
        applyTokenHeaders(headers, tokenMode);
        return ResponseEntity.status(status)
                .headers(headers)
                .body(body);
    }

    /**
     * Makes the accepted credential visible to callers. Legacy project tokens still work for the
     * default environment during the compatibility period, but every response marks them so
     * clients can migrate before the cutoff.
     */
    private void applyTokenHeaders(HttpHeaders headers, String tokenMode) {
        if (tokenMode == null) {
            return;
        }
        headers.set("X-Mock-Token-Mode", tokenMode);
        if ("LEGACY_PROJECT_DEFAULT_ENV".equals(tokenMode)) {
            headers.set("X-Mock-Token-Deprecated", "project token is accepted only for the default environment");
        }
    }
}
