package com.example.mockplatform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Same-origin/CSRF guard for cookie-authenticated state-changing requests.
 *
 * <p>Session cookies use SameSite=Lax. This filter adds a server-side check: when a browser sends
 * an Origin (or Referer fallback), unsafe /api and /mock requests must come from the same host,
 * a configured CORS origin, or a loopback origin. Non-browser clients without Origin keep working.
 * The guard is active in both local and authenticated modes.</p>
 */
public class SameOriginFilter extends OncePerRequestFilter {

    public static final String ERROR_CODE = "CSRF_ORIGIN_REJECTED";
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final List<String> allowedOrigins;
    private final ObjectMapper objectMapper;

    public SameOriginFilter(List<String> allowedOrigins, ObjectMapper objectMapper) {
        this.allowedOrigins = allowedOrigins;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            filterChain.doFilter(request, response);
            return;
        }
        String path = request.getRequestURI();
        if (!path.startsWith("/api/") && !path.startsWith("/mock/")) {
            filterChain.doFilter(request, response);
            return;
        }

        String source = request.getHeader("Origin");
        if (source == null || source.isBlank()) {
            source = request.getHeader("Referer");
        }
        if (source == null || source.isBlank()) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!isAllowed(source, request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", HttpServletResponse.SC_FORBIDDEN);
            payload.put("code", ERROR_CODE);
            payload.put("message", "请求来源校验失败");
            objectMapper.writeValue(response.getWriter(), payload);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean isAllowed(String source, HttpServletRequest request) {
        if ("null".equalsIgnoreCase(source)) {
            return false;
        }
        URI uri;
        try {
            uri = URI.create(source.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return false;
        }
        for (String allowed : allowedOrigins) {
            if (allowed.equalsIgnoreCase(source.trim())) {
                return true;
            }
        }
        if (LoopbackAddress.isHostHeader(host)) {
            return true;
        }
        String requestHost = request.getHeader("Host");
        if (requestHost != null) {
            String normalized = requestHost.trim().toLowerCase(Locale.ROOT);
            int colon = normalized.indexOf(':');
            if (colon > 0) {
                normalized = normalized.substring(0, colon);
            }
            return host.equalsIgnoreCase(normalized);
        }
        return false;
    }
}
