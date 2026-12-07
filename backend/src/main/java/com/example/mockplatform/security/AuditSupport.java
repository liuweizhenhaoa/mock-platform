package com.example.mockplatform.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Single source of truth for the actor stored in owner / createdBy / updatedBy / activity
 * fields.
 *
 * <p>With authentication enabled the authenticated login name is used. In no-login mode the
 * fixed local identity {@value #LOCAL_ACTOR} is used instead; it is never null or "admin" so
 * both modes share exactly the same field structure and UI rendering.</p>
 */
public final class AuditSupport {

    public static final String LOCAL_ACTOR = "local";

    private AuditSupport() {
    }

    public static String currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            return LOCAL_ACTOR;
        }
        return authentication.getName();
    }
}
