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

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class HttpMockService {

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
        Project project = projectRepository.findByCode(projectCode).orElse(null);
        if (project == null) {
            return error(HttpStatus.NOT_FOUND, Map.of(
                    "matched", false,
                    "message", "Project code '" + projectCode + "' not found"));
        }

        String path = extractPath(request, projectCode);
        String queryString = request.getQueryString();

        if (mockTokenAuth.isRequired()
                && !mockTokenAuth.verify(project, request.getHeader("X-Mock-Token"), request.getParameter("token"))) {
            long elapsedMs = elapsedMs(startedAt);
            logService.record(project.getId(), "HTTP", request.getMethod() + " " + path, false,
                    requestSummary(request, path, queryString), "invalid or missing mock token", elapsedMs);
            return error(HttpStatus.UNAUTHORIZED, Map.of(
                    "matched", false,
                    "message", "Invalid or missing X-Mock-Token"));
        }

        List<HttpMockRule> rules =
                ruleRepository.findByProjectIdAndEnabledTrueOrderByPriorityDescIdAsc(project.getId());

        for (HttpMockRule rule : rules) {
            if (matches(rule, request, path)) {
                return respond(project, rule, request, path, queryString, startedAt);
            }
        }

        long elapsedMs = elapsedMs(startedAt);
        logService.record(project.getId(), "HTTP", request.getMethod() + " " + path, false,
                requestSummary(request, path, queryString),
                "no rule matched", elapsedMs);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("matched", false);
        payload.put("message", "No mock rule matched this request");
        payload.put("project", projectCode);
        payload.put("method", request.getMethod());
        payload.put("path", path);
        return error(HttpStatus.NOT_FOUND, payload);
    }

    private ResponseEntity<byte[]> respond(Project project, HttpMockRule rule, HttpServletRequest request,
                                           String path, String queryString, long startedAt) {
        try {
            if (rule.getDelayMs() > 0) {
                Thread.sleep(rule.getDelayMs());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(HttpStatus.INTERNAL_SERVER_ERROR,
                    Map.of("matched", false, "message", "Mock delay interrupted"));
        }

        String body = rule.getResponseBody() == null ? "" : rule.getResponseBody();
        HttpHeaders headers = new HttpHeaders();
        try {
            headers.setContentType(MediaType.parseMediaType(rule.getContentType()));
        } catch (IllegalArgumentException e) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        headers.set("X-Mock-Rule-Id", String.valueOf(rule.getId()));
        headers.set("X-Mock-Delay-Ms", String.valueOf(rule.getDelayMs()));

        long elapsedMs = elapsedMs(startedAt);
        logService.record(project.getId(), "HTTP", request.getMethod() + " " + path, true,
                requestSummary(request, path, queryString),
                rule.getStatusCode() + " " + snippet(body), elapsedMs);

        return ResponseEntity.status(rule.getStatusCode())
                .headers(headers)
                .body(body.getBytes(StandardCharsets.UTF_8));
    }

    private boolean matches(HttpMockRule rule, HttpServletRequest request, String path) {
        String method = rule.getMethod();
        if (!"ANY".equalsIgnoreCase(method) && !method.equalsIgnoreCase(request.getMethod())) {
            return false;
        }
        if (!pathMatches(rule.getPath(), path)) {
            return false;
        }
        return headersMatch(rule, request) && queryMatch(rule, request);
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

    private String requestSummary(HttpServletRequest request, String path, String queryString) {
        StringBuilder sb = new StringBuilder();
        sb.append(request.getMethod()).append(' ').append(path);
        if (queryString != null && !queryString.isBlank()) {
            sb.append('?').append(queryString);
        }
        appendHeader(sb, request, "X-Debug");
        return sb.toString();
    }

    private void appendHeader(StringBuilder sb, HttpServletRequest request, String name) {
        String value = request.getHeader(name);
        if (value != null) {
            sb.append(" [").append(name).append(": ").append(value).append(']');
        }
    }

    private String snippet(String body) {
        return body.length() <= 1000 ? body : body.substring(0, 1000) + "...[truncated]";
    }

    private long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000;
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
