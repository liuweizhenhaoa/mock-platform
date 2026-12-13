package com.example.mockplatform.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Authentication is opt-in: only an explicit flag or configured credentials enable it. Stored
 * accounts are deliberately not part of the constructor, so their presence cannot flip the mode.
 */
class AuthModeTest {

    @Test
    void loopbackWithoutConfigurationStaysLocal() {
        AuthMode mode = auth("", "127.0.0.1", "", "", "");

        assertThat(mode.isLocalMode()).isTrue();
        assertThat(mode.isEnabled()).isFalse();
        assertThat(mode.isLoopbackBinding()).isTrue();
        assertThat(mode.getAdminUsername()).isEqualTo("admin");
    }

    @Test
    void explicitFlagEnablesAuthentication() {
        assertThat(auth("true", "127.0.0.1", "", "", "").isEnabled()).isTrue();
    }

    @Test
    void adminPasswordEnablesAuthentication() {
        assertThat(auth("", "127.0.0.1", "Configured#2026x", "", "").isEnabled()).isTrue();
    }

    @Test
    void secondaryCredentialsEnableAuthentication() {
        AuthMode mode = auth("", "127.0.0.1", "", "reviewer", "Review#2026x");

        assertThat(mode.isEnabled()).isTrue();
    }

    @Test
    void explicitFalseDoesNotOverrideConfiguredCredentials() {
        assertThat(auth("false", "127.0.0.1", "Configured#2026x", "", "").isEnabled()).isTrue();
    }

    @Test
    void nonLoopbackWithoutConfigurationRefusesToStart() {
        assertThatThrownBy(() -> auth("", "0.0.0.0", "", "", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Refusing to start in local no-login mode on non-loopback address");
    }

    @Test
    void explicitFalseAllowsNonLoopbackLocalMode() {
        AuthMode mode = auth("false", "0.0.0.0", "", "", "");

        assertThat(mode.isLocalMode()).isTrue();
        assertThat(mode.isEnabled()).isFalse();
        assertThat(mode.isLoopbackBinding()).isFalse();
    }

    @Test
    void nonLoopbackWithExplicitConfigurationStartsAuthenticated() {
        assertThat(auth("true", "0.0.0.0", "", "", "").isEnabled()).isTrue();
    }

    @Test
    void invalidFlagValueIsRejected() {
        assertThatThrownBy(() -> auth("yes", "127.0.0.1", "", "", ""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mock.auth.enabled must be empty, 'true' or 'false'");
    }

    private AuthMode auth(String enabled, String bind, String adminPassword,
                          String secondaryUser, String secondaryPassword) {
        return new AuthMode(enabled, bind, "admin", adminPassword, secondaryUser, secondaryPassword);
    }
}
