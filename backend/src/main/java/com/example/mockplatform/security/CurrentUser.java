package com.example.mockplatform.security;

import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Resolves the login name of the current session user.
 */
public final class CurrentUser {

    private CurrentUser() {
    }

    /**
     * Login name used for project ownership checks. It resolves through the same actor source as
     * audit fields, so no-login mode gets the fixed {@code local} identity instead of null/throw.
     */
    public static String username() {
        return AuditSupport.currentActor();
    }

    public static boolean isAdmin() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return false;
        }
        return authentication.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_ADMIN".equals(authority.getAuthority()));
    }

    /**
     * Import/export reads and overwrites every project configuration, so it is restricted to
     * administrators. The UI hides the entry for other roles as well.
     */
    public static void requireAdmin() {
        if (!isAdmin()) {
            throw new AccessDeniedException("Administrator role required");
        }
    }
}
