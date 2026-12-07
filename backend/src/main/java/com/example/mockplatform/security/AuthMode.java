package com.example.mockplatform.security;

import com.example.mockplatform.repository.AppUserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Resolves the process-wide operating mode.
 *
 * <p>Local single-user mode is the default: no login, a fixed {@code local} identity and no
 * cross-user/cross-project authorization boundary. Login is enabled when an account exists, when
 * credentials are configured, when {@code mock.auth.enabled=true}, or when the server binds to a
 * non-loopback address. A non-loopback bind without any authentication configuration fails
 * startup instead of silently exposing an unauthenticated control plane.</p>
 */
@Slf4j
@Component
public class AuthMode {

    public static final String LOCAL_USERNAME = "local";
    public static final String LOCAL_DISPLAY_NAME = "本机用户";

    private final boolean enabled;
    private final boolean loopbackBinding;
    private final String adminUsername;

    public AuthMode(AppUserRepository appUserRepository,
                    @Value("${mock.auth.enabled:}") String enabledSetting,
                    @Value("${server.address:127.0.0.1}") String serverAddress,
                    @Value("${MOCK_ADMIN_USER:admin}") String adminUsername,
                    @Value("${MOCK_ADMIN_PASSWORD:}") String adminPassword,
                    @Value("${MOCK_USER_USER:}") String secondaryUser,
                    @Value("${MOCK_USER_PASSWORD:}") String secondaryPassword) {
        this.adminUsername = adminUsername;
        this.loopbackBinding = LoopbackAddress.isBindAddress(serverAddress);

        String setting = enabledSetting == null ? "" : enabledSetting.trim().toLowerCase();
        if (!setting.isEmpty() && !"true".equals(setting) && !"false".equals(setting)) {
            throw new IllegalStateException(
                    "mock.auth.enabled must be empty, 'true' or 'false' (got '" + enabledSetting + "')");
        }
        boolean forcedByConfig = "true".equals(setting);
        boolean configuredCredentials = !isBlank(adminPassword)
                || (!isBlank(secondaryUser) && !isBlank(secondaryPassword));
        boolean existingAccounts = appUserRepository.count() > 0;
        boolean authRequested = forcedByConfig || configuredCredentials || existingAccounts;

        if (!loopbackBinding && !authRequested) {
            throw new IllegalStateException("Refusing to start in local no-login mode on non-loopback address '"
                    + serverAddress + "'. Configure an account (MOCK_ADMIN_PASSWORD) or set "
                    + "MOCK_AUTH_ENABLED=true so external access requires a login. "
                    + "Local single-user mode is only safe while bound to 127.0.0.1 or ::1.");
        }

        this.enabled = authRequested || !loopbackBinding;
        AuditSupport.setFallbackActor(enabled ? "system" : LOCAL_USERNAME);

        if (enabled) {
            log.info("Authentication enabled (accounts={}, credentialsConfigured={}, forced={}, bind={}).",
                    existingAccounts, configuredCredentials, forcedByConfig, serverAddress);
        } else {
            log.info("Local single-user mode: no login, fixed identity '{}'. "
                            + "Bind address is {}. Configure an account or bind a non-loopback address "
                            + "to require authentication.",
                    LOCAL_USERNAME, serverAddress);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public boolean isLocalMode() {
        return !enabled;
    }

    public boolean isLoopbackBinding() {
        return loopbackBinding;
    }

    public String getAdminUsername() {
        return adminUsername;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
