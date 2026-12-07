package com.example.mockplatform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Blocks reverse-proxy / DNS-rebinding style access while running in local no-login mode.
 *
 * <p>Only loopback Host headers are accepted and any request carrying
 * {@code X-Forwarded-For} is rejected. External access must enable authentication first.</p>
 */
public class LocalModeGuardFilter extends OncePerRequestFilter {

    public static final String ERROR_CODE = "LOCAL_MODE_EXTERNAL_ACCESS_BLOCKED";
    public static final String ERROR_MESSAGE = "请开启认证后从外部访问";

    private final AuthMode authMode;
    private final ObjectMapper objectMapper;

    public LocalModeGuardFilter(AuthMode authMode, ObjectMapper objectMapper) {
        this.authMode = authMode;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (authMode.isEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }

        String forwardedFor = request.getHeader("X-Forwarded-For");
        String host = request.getHeader("Host");
        if (forwardedFor != null || !LoopbackAddress.isHostHeader(host)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", HttpServletResponse.SC_FORBIDDEN);
            payload.put("code", ERROR_CODE);
            payload.put("message", ERROR_MESSAGE);
            objectMapper.writeValue(response.getWriter(), payload);
            return;
        }

        filterChain.doFilter(request, response);
    }
}
