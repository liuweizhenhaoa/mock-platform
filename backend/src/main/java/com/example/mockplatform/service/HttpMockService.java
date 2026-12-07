package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.MockTokenAuth;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class HttpMockService {

    /** The mock does not consume request bodies, but logs the first 4KB; 64KB is enough to decide. */
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Pattern CHARSET = Pattern.compile("(?i)charset\\s*=\\s*\"?([A-Za-z0-9._-]+)");

    private final ProjectRepository projectRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final LogService logService;
    private final JsonSupport jsonSupport;
    private final MockTokenAuth mockTokenAuth;

    public HttpMockService(ProjectRepository projectRepository,
                           HttpMockRuleRepository ruleRepository,
                           LogService logService,
                           JsonSupport jsonSupport,
                           MockTokenAuth mockTokenAuth) {
        this.projectRepository = projectRepository;
        this.ruleRepository = ruleRepository;
        this.logService = logService;
        this.jsonSupport = jsonSupport;
        this.mockTokenAuth = mockTokenAuth;
    }

    public ResponseEntity<byte[]> handle(String projectCode, HttpServletRequest request) {
        long startedAt = System.nanoTime();
        String path = extractPath(request, projectCode);
        String queryString = request.getQueryString();
        String safeQuery = sanitizeQuery(queryString);
        String method = request.getMethod();
        String target = method + " " + path + (safeQuery == null || safeQuery.isBlank() ? "" : "?" + safeQuery);

        // Read the body once. It is not used for rule matching, so no stream is re-opened later.
        byte[] rawBody = readBody(request);
        String headers = LogSanitizer.headers(request);
        String body = LogSanitizer.body(request.getContentType(), rawBody);

        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            logService.record(null, "HTTP", target, false, null, null, "PROJECT_NOT_FOUND",
                    requestSummary(method, path, queryString), headers, body,
                    "404 project code '" + projectCode + "' not found", elapsedMsCeil(startedAt));
            return error(HttpStatus.NOT_FOUND, Map.of(
                    "matched", false,
                    "message", "Project code '" + projectCode + "' not found"));
        }

        String paramToken = queryParameter(queryString, "token");
        if (paramToken == null) {
            paramToken = formParameter(rawBody, request.getContentType(), "token");
        }
        if (mockTokenAuth.isRequired()
                && !mockTokenAuth.verify(project, request.getHeader("X-Mock-Token"), paramToken)) {
            logService.record(project.getId(), "HTTP", target, false, null, null, "MOCK_TOKEN_INVALID",
                    requestSummary(method, path, queryString), headers, body,
                    "401 invalid or missing X-Mock-Token", elapsedMsCeil(startedAt));
            return error(HttpStatus.UNAUTHORIZED, Map.of(
                    "matched", false,
                    "message", "Invalid or missing X-Mock-Token"));
        }

        List<HttpMockRule> rules =
                ruleRepository.findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(project.getId());

        String missReason = "NO_RULE";
        for (HttpMockRule rule : rules) {
            if (matches(rule, request, path)) {
                return respond(project, rule, request, method, path, queryString, headers, body, startedAt);
            }
            String reason = missReasonFor(rule, request, path);
            if ("NO_RULE".equals(missReason) && reason != null) {
                missReason = reason;
            }
        }

        logService.record(project.getId(), "HTTP", target, false, null, null, missReason,
                requestSummary(method, path, queryString), headers, body,
                "404 No mock rule matched", elapsedMsCeil(startedAt));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("matched", false);
        payload.put("message", "No mock rule matched this request");
        payload.put("project", projectCode);
        payload.put("method", method);
        payload.put("path", path);
        return error(HttpStatus.NOT_FOUND, payload);
    }

    private ResponseEntity<byte[]> respond(Project project, HttpMockRule rule, HttpServletRequest request,
                                           String method, String path, String queryString,
                                           String headers, String body, long startedAt) {
        try {
            if (rule.getDelayMs() > 0) {
                Thread.sleep(rule.getDelayMs());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logService.record(project.getId(), "HTTP", method + " " + path, false,
                    rule.getId(), rule.getName(), "DELAY_INTERRUPTED",
                    requestSummary(method, path, queryString), headers, body,
                    "500 mock delay interrupted", elapsedMsCeil(startedAt));
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    Map.of("matched", false, "message", "Mock delay interrupted"));
        }

        String responseBody = rule.getResponseBody() == null ? "" : rule.getResponseBody();
        HttpHeaders responseHeaders = new HttpHeaders();
        try {
            responseHeaders.setContentType(MediaType.parseMediaType(rule.getContentType()));
        } catch (IllegalArgumentException e) {
            responseHeaders.setContentType(MediaType.APPLICATION_JSON);
        }
        responseHeaders.set("X-Mock-Rule-Id", String.valueOf(rule.getId()));
        responseHeaders.set("X-Mock-Delay-Ms", String.valueOf(rule.getDelayMs()));

        logService.record(project.getId(), "HTTP", method + " " + path, true,
                rule.getId(), rule.getName(), null,
                requestSummary(method, path, queryString), headers, body,
                rule.getStatusCode() + " " + snippet(responseBody), elapsedMsCeil(startedAt));

        return ResponseEntity.status(rule.getStatusCode())
                .headers(responseHeaders)
                .body(responseBody.getBytes(StandardCharsets.UTF_8));
    }

    private boolean matches(HttpMockRule rule, HttpServletRequest request, String path) {
        return methodMatches(rule, request) && pathMatches(rule.getPath(), path)
                && headersMatch(rule, request) && queryMatch(rule, request);
    }

    private String missReasonFor(HttpMockRule rule, HttpServletRequest request, String path) {
        if (!methodMatches(rule, request) || !pathMatches(rule.getPath(), path)) {
            return null;
        }
        if (!headersMatch(rule, request)) {
            return "HEADERS_MISMATCH";
        }
        if (!queryMatch(rule, request)) {
            return "QUERY_MISMATCH";
        }
        return null;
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

    private byte[] readBody(HttpServletRequest request) {
        if (request.getContentLengthLong() == 0) {
            return new byte[0];
        }
        try {
            return request.getInputStream().readNBytes(MAX_BODY_BYTES);
        } catch (IOException e) {
            log.debug("Unable to read mock request body: {}", e.getMessage());
            return new byte[0];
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
        if (body.length == 0 || contentType == null
                || !contentType.toLowerCase().startsWith("application/x-www-form-urlencoded")) {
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

    private String snippet(String body) {
        return body.length() <= 1000 ? body : body.substring(0, 1000) + "...[truncated]";
    }

    private long elapsedMsCeil(long startedAt) {
        return Math.max(1, (System.nanoTime() - startedAt + 999_999) / 1_000_000);
    }

    private ResponseEntity<byte[]> error(HttpStatus status, Map<String, Object> payload) {
        byte[] body;
        try {
            body = jsonSupport.write(payload).getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            log.warn("Unable to serialize mock error body", e);
            body = "{\"matched\":false}".getBytes(StandardCharsets.UTF_8);
        }
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }
}
