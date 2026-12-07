package com.example.mockplatform.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Resolves the actor used for createdBy / updatedBy audit fields.
 * Startup seeding and other unauthenticated writes fall back to "admin"
 * (the owner of legacy data).
 */
public final class AuditSupport {

    public static final String FALLBACK_ACTOR = "admin";

    private AuditSupport() {
    }

    public static String currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            return FALLBACK_ACTOR;
        }
        return authentication.getName();
    }
}
