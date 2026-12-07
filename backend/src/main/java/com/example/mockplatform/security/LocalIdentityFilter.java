package com.example.mockplatform.security;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.util.List;

/**
 * In local no-login mode every request runs as the fixed {@code local} identity with the
 * administrator role. Owner checks are bypassed separately by ProjectGuard; audit fields and
 * project ownership therefore consistently record {@code local}.
 */
public class LocalIdentityFilter extends OncePerRequestFilter {

    private final AuthMode authMode;

    public LocalIdentityFilter(AuthMode authMode) {
        this.authMode = authMode;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (authMode.isLocalMode()) {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(
                    AuthMode.LOCAL_USERNAME, null,
                    List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(context);
        }
        filterChain.doFilter(request, response);
    }
}
