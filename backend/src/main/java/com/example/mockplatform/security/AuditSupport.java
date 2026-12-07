package com.example.mockplatform.security;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Single source of truth for the actor stored in owner / createdBy / updatedBy / activity
 * fields.
 *
 * <p>HTTP requests in local no-login mode carry the fixed {@code local} identity. Startup
 * seeding sets an explicit identity too; the fallback is only a last-resort default and is
 * configured by AuthMode ({@code local} in local mode, {@code system} when authentication is on).</p>
 */
public final class AuditSupport {

    public static final String LOCAL_ACTOR = "local";

    private static volatile String fallbackActor = "system";

    private AuditSupport() {
    }

    public static void setFallbackActor(String actor) {
        fallbackActor = actor == null || actor.isBlank() ? "system" : actor;
    }

    public static String currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            return fallbackActor;
        }
        return authentication.getName();
    }
}
