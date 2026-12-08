package com.example.mockplatform.security;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Decides whether /mock/** requires a token and which token is accepted.
 *
 * <p>Environment tokens are the primary credential and only work for their own environment.
 * During the compatibility period the legacy project token is still accepted, but exclusively
 * for the project's default environment.</p>
 *
 * <p>Public by default while the server binds to loopback only. As soon as the server listens on
 * a non-loopback address, or {@code mock.require-token=true} is set, every /mock/** request must
 * present a valid environment token (or the compatibility project token on the default env).</p>
 */
@Component
public class MockTokenAuth {

    private final boolean required;
    private final boolean legacyProjectTokenCompatibility;

    public MockTokenAuth(@Value("${mock.require-token:false}") boolean requireToken,
                         @Value("${server.address:127.0.0.1}") String serverAddress,
                         @Value("${mock.legacy-project-token-compat:true}") boolean legacyProjectTokenCompatibility) {
        this.required = requireToken || !LoopbackAddress.isBindAddress(serverAddress);
        this.legacyProjectTokenCompatibility = legacyProjectTokenCompatibility;
    }

    public boolean isRequired() {
        return required;
    }

    public boolean isLegacyProjectTokenCompatibilityEnabled() {
        return legacyProjectTokenCompatibility;
    }

    /**
     * @param environment the environment selected by {@code X-Mock-Env}, or the default one
     * @param headerToken {@code X-Mock-Token}
     * @param paramToken  {@code ?token=} or form field, used as a fallback
     */
    public Verification verify(Project project, Environment environment,
                               String headerToken, String paramToken) {
        if (!required) {
            return Verification.ALLOWED;
        }
        String token = headerToken != null && !headerToken.isBlank() ? headerToken : paramToken;
        if (token == null || token.isBlank()) {
            return Verification.INVALID;
        }
        if (!environment.isMockTokenDisabled()
                && safeEquals(environment.getMockToken(), token)) {
            return Verification.ENVIRONMENT;
        }
        // Compatibility: the old project token only maps to the default environment. It must
        // never authorize a non-default environment, even if that environment token was revoked.
        if (legacyProjectTokenCompatibility
                && environment.isDefault()
                && safeEquals(project.getMockToken(), token)) {
            return Verification.LEGACY_PROJECT_DEFAULT_ENV;
        }
        return Verification.INVALID;
    }

    private boolean safeEquals(String expected, String actual) {
        if (expected == null || expected.isBlank() || actual == null || actual.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    /** Result of token validation, including whether the deprecated project token was used. */
    public record Verification(boolean valid, boolean legacyProjectToken) {
        static final Verification ALLOWED = new Verification(true, false);
        static final Verification ENVIRONMENT = new Verification(true, false);
        static final Verification LEGACY_PROJECT_DEFAULT_ENV = new Verification(true, true);
        static final Verification INVALID = new Verification(false, false);

        public String mode() {
            if (!valid) {
                return "INVALID";
            }
            return legacyProjectToken ? "LEGACY_PROJECT_DEFAULT_ENV" : "ENVIRONMENT";
        }
    }
}
