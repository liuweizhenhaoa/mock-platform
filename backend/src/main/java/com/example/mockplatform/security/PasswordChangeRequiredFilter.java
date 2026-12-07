package com.example.mockplatform.security;

import com.example.mockplatform.service.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Blocks every /api request while the authenticated account still uses its
 * first-login password. Only the endpoints required to inspect state, change the
 * password, or log out remain reachable.
 */
public class PasswordChangeRequiredFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED_PATHS = Set.of(
            "/api/auth/me",
            "/api/auth/change-password",
            "/api/auth/logout"
    );

    private final AccountService accountService;
    private final ObjectMapper objectMapper;

    public PasswordChangeRequiredFilter(AccountService accountService, ObjectMapper objectMapper) {
        this.accountService = accountService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null
                && authentication.isAuthenticated()
                && !(authentication instanceof AnonymousAuthenticationToken)
                && "OPTIONS".equalsIgnoreCase(request.getMethod()) == false
                && accountService.mustChangePassword(authentication.getName())
                && blocks(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            response.setCharacterEncoding("UTF-8");
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", HttpServletResponse.SC_FORBIDDEN);
            payload.put("code", "PASSWORD_CHANGE_REQUIRED");
            payload.put("message", "Password change required");
            objectMapper.writeValue(response.getWriter(), payload);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private boolean blocks(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            return false;
        }
        return !ALLOWED_PATHS.contains(path);
    }
}
