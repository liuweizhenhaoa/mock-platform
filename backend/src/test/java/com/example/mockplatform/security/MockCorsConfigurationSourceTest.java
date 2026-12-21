package com.example.mockplatform.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The CORS source reflects the allowed origin per request, adds loopback-any-port only in local
 * single-user mode, and never widens the list to "*".
 */
class MockCorsConfigurationSourceTest {

    private static final List<String> CONFIGURED = List.of("http://localhost:5173");

    private static CorsConfiguration template() {
        CorsConfiguration template = new CorsConfiguration();
        template.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        template.setAllowedHeaders(List.of("*"));
        template.setExposedHeaders(List.of("X-Mock-Result"));
        template.setMaxAge(3600L);
        return template;
    }

    private static MockCorsConfigurationSource source(boolean loopbackAnyPort) {
        return new MockCorsConfigurationSource(template(), CONFIGURED, loopbackAnyPort);
    }

    private static MockHttpServletRequest request(String path, String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        request.setRequestURI(path);
        if (origin != null) {
            request.addHeader("Origin", origin);
        }
        return request;
    }

    @Test
    void reflectsTheExactOriginInsteadOfPublishingAWildcard() {
        CorsConfiguration config = source(false)
                .getCorsConfiguration(request("/api/mock-client/config", "http://localhost:5173"));
        assertThat(config).isNotNull();
        assertThat(config.getAllowedOrigins()).containsExactly("http://localhost:5173");
        assertThat(config.getAllowCredentials()).isTrue();
        assertThat(config.getAllowedMethods()).contains("POST");
        assertThat(config.getExposedHeaders()).contains("X-Mock-Result");
    }

    @Test
    void rejectsUnlistedOriginsWithAnEmptyAllowList() {
        CorsConfiguration config = source(false)
                .getCorsConfiguration(request("/api/projects", "http://evil.example"));
        assertThat(config).isNotNull();
        assertThat(config.getAllowedOrigins()).isNull();
    }

    @Test
    void localModeAcceptsAnyLoopbackPortAndNothingElse() {
        MockCorsConfigurationSource local = source(true);
        for (String origin : List.of("http://localhost:4173", "http://127.0.0.1:3000",
                "http://[::1]:8080", "http://127.0.0.42:5199", "https://localhost:5173",
                "http://app.localhost:5173")) {
            assertThat(local.isAllowed(origin)).as(origin).isTrue();
        }
        for (String origin : List.of("http://192.168.1.20:5173", "http://10.0.0.5:3000",
                "https://shop.example.com", "http://localhost.evil.example", "null", "",
                "file:///tmp/index.html")) {
            assertThat(local.isAllowed(origin)).as(origin).isFalse();
        }
    }

    @Test
    void configuredOriginsStayValidInAuthenticatedMode() {
        assertThat(source(false).isAllowed("http://localhost:5173")).isTrue();
        assertThat(source(false).isAllowed("http://127.0.0.1:5173")).isFalse();
        assertThat(source(true).isAllowed("http://127.0.0.1:5173")).isTrue();
    }

    @Test
    void outOfScopePathsGetNoCorsConfiguration() {
        MockCorsConfigurationSource local = source(true);
        assertThat(local.getCorsConfiguration(request("/index.html", "http://localhost:4173"))).isNull();
        assertThat(local.getCorsConfiguration(request("/actuator/health", "http://evil.example"))).isNull();
    }

    @Test
    void loopbackDetectionDoesNotResolveHostnames() {
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://localhost:5173")).isTrue();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://LOCALHOST:5173")).isTrue();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://127.1.2.3:5173")).isTrue();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://[::1]:5173")).isTrue();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://127.0.0.1.not-dns:5173")).isFalse();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("http://0.0.0.0:5173")).isFalse();
        assertThat(MockCorsConfigurationSource.isLoopbackOrigin("not-a-url")).isFalse();
    }
}
