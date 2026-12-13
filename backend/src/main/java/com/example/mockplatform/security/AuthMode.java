package com.example.mockplatform.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Resolves the process-wide operating mode.
 *
 * <p>Local single-user mode is the default: no login, a fixed {@code local} identity and no
 * cross-user/cross-project authorization boundary. Login is enabled only by an explicit
 * configuration: {@code mock.auth.enabled=true} or configured credentials. Historical
 * {@code app_users} rows are preserved but never enable authentication on their own. A
 * non-loopback bind without any authentication is rejected at startup unless local no-login mode
 * is explicitly requested with {@code mock.auth.enabled=false} (for intentionally trusted
 * deployments behind a local forwarder); the startup log then carries a warning.</p>
 */
@Slf4j
@Component
public class AuthMode {

    public static final String LOCAL_USERNAME = "local";
    public static final String LOCAL_DISPLAY_NAME = "本机用户";

    private final boolean enabled;
    private final boolean loopbackBinding;
    private final String adminUsername;

    public AuthMode(@Value("${mock.auth.enabled:}") String enabledSetting,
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
        boolean explicitlyDisabled = "false".equals(setting);
        boolean configuredCredentials = !isBlank(adminPassword)
                || (!isBlank(secondaryUser) && !isBlank(secondaryPassword));
        boolean authRequested = forcedByConfig || configuredCredentials;

        if (!loopbackBinding && !authRequested && !explicitlyDisabled) {
            throw new IllegalStateException("Refusing to start in local no-login mode on non-loopback address '"
                    + serverAddress + "'. Configure an account (MOCK_ADMIN_PASSWORD) or set "
                    + "MOCK_AUTH_ENABLED=true so external access requires a login. Local single-user mode "
                    + "is only safe while bound to 127.0.0.1 or ::1 unless explicitly allowed with "
                    + "MOCK_AUTH_ENABLED=false.");
        }

        this.enabled = authRequested || (!loopbackBinding && !explicitlyDisabled);
        AuditSupport.setFallbackActor(enabled ? "system" : LOCAL_USERNAME);

        if (enabled) {
            log.info("Authentication enabled (credentialsConfigured={}, forced={}, bind={}).",
                    configuredCredentials, forcedByConfig, serverAddress);
        } else {
            if (!loopbackBinding) {
                log.warn("Local single-user mode explicitly enabled on non-loopback bind {} "
                        + "(MOCK_AUTH_ENABLED=false). Every request runs as '{}'; keep this port "
                        + "reachable only through the trusted local forwarder.", serverAddress, LOCAL_USERNAME);
            } else {
                log.info("Local single-user mode: no login, fixed identity '{}'. "
                                + "Bind address is {}. Historical accounts do not enable login; configure "
                                + "credentials or MOCK_AUTH_ENABLED=true to require authentication.",
                        LOCAL_USERNAME, serverAddress);
            }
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
