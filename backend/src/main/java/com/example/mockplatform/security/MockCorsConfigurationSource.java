package com.example.mockplatform.security;

import org.springframework.http.HttpHeaders;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import jakarta.servlet.http.HttpServletRequest;

import java.util.List;
import java.util.Locale;

/**
 * CORS source for the platform API, the mock entry and the frontend bootstrap config.
 *
 * <p>The allowed origin is reflected per request instead of being published as {@code "*"}, because
 * the admin UI needs session cookies ({@code Allow-Credentials}) and the browser rejects the
 * {@code "*"} + credentials combination. On top of the configured list, local single-user mode
 * accepts <em>any</em> loopback port: business frontends normally start a dev server on 5173, 5174,
 * 3000 or 8080, and asking every developer to edit {@code MOCK_CORS_ALLOWED_ORIGINS} and restart the
 * platform is both unsafe (people reach for {@code "*"}) and pointless — loopback traffic is already
 * restricted by {@link LocalModeGuardFilter}. Authenticated deployments stay on the explicit list.</p>
 */
public class MockCorsConfigurationSource implements CorsConfigurationSource {

    /** Paths whose cross-origin traffic gets an explicit allow/reject decision. */
    private static final List<String> PROTECTED_PREFIXES = List.of("/api/", "/mock/");

    private final CorsConfiguration template;
    private final List<String> configuredOrigins;
    private final boolean loopbackAnyPort;

    public MockCorsConfigurationSource(CorsConfiguration template,
                                       List<String> configuredOrigins,
                                       boolean loopbackAnyPort) {
        this.template = template;
        this.configuredOrigins = List.copyOf(configuredOrigins);
        this.loopbackAnyPort = loopbackAnyPort;
    }

    @Override
    public CorsConfiguration getCorsConfiguration(HttpServletRequest request) {
        if (!isProtected(request.getRequestURI())) {
            // Out of scope (static assets, actuator): the request simply carries no CORS headers.
            return null;
        }
        CorsConfiguration effective = new CorsConfiguration();
        effective.setAllowedMethods(template.getAllowedMethods());
        effective.setAllowedHeaders(template.getAllowedHeaders());
        effective.setExposedHeaders(template.getExposedHeaders());
        effective.setMaxAge(template.getMaxAge());
        effective.setAllowCredentials(true);
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin != null && isAllowed(origin.trim())) {
            effective.setAllowedOrigins(List.of(origin.trim()));
        }
        // An empty allow list makes the processor reject with a readable 403 payload.
        return effective;
    }

    private static boolean isProtected(String path) {
        if (path == null) {
            return false;
        }
        for (String prefix : PROTECTED_PREFIXES) {
            if (path.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public boolean isAllowed(String origin) {
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin)) {
            return false;
        }
        String value = origin.trim();
        for (String allowed : configuredOrigins) {
            if (allowed.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return loopbackAnyPort && isLoopbackOrigin(value);
    }

    public List<String> getConfiguredOrigins() {
        return configuredOrigins;
    }

    public boolean isLoopbackAnyPort() {
        return loopbackAnyPort;
    }

    /**
     * True for {@code http(s)://localhost[:port]}, {@code http(s)://127.x.x.x[:port]} and the IPv6
     * loopback literal. No DNS resolution is attempted: an origin that merely resolves to this
     * machine is not provably loopback from the header alone.
     */
    static boolean isLoopbackOrigin(String origin) {
        try {
            java.net.URI uri = java.net.URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (host == null || scheme == null) {
                return false;
            }
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String value = host.toLowerCase(Locale.ROOT);
            if (value.startsWith("[") && value.endsWith("]")) {
                value = value.substring(1, value.length() - 1);
            }
            // "*.localhost" resolves to loopback on browsers that implement the reserved TLD
            // (RFC 6761); it cannot be delegated to an external name server.
            return "localhost".equals(value)
                    || value.endsWith(".localhost")
                    || "::1".equals(value)
                    || "0:0:0:0:0:0:0:1".equals(value)
                    || value.matches("127(\\.\\d{1,3}){3}");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
