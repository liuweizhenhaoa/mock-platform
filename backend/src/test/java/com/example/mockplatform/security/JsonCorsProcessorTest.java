package com.example.mockplatform.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.cors.CorsConfiguration;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A rejected CORS request must be explainable from the response body alone: "Invalid CORS request"
 * tells a first-time frontend developer nothing.
 */
class JsonCorsProcessorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private JsonCorsProcessor processor(boolean loopbackAnyPort) {
        CorsConfiguration template = new CorsConfiguration();
        template.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        template.setAllowedHeaders(List.of("*"));
        MockCorsConfigurationSource source = new MockCorsConfigurationSource(
                template, List.of("http://localhost:5173"), loopbackAnyPort);
        JsonCorsProcessor processor = new JsonCorsProcessor(objectMapper, () -> source);
        return processor;
    }

    private MockHttpServletRequest preflight(String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest("OPTIONS", "/api/mock-client/config");
        request.setRequestURI("/api/mock-client/config");
        request.addHeader(HttpHeaders.ORIGIN, origin);
        request.addHeader(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET");
        return request;
    }

    @Test
    @SuppressWarnings("unchecked")
    void rejectionCarriesCodeMessageAndActionableHint() throws Exception {
        CorsConfiguration unlisted = new CorsConfiguration();
        unlisted.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        unlisted.setAllowCredentials(true);

        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = processor(false).processRequest(unlisted, preflight("http://localhost:5199"), response);

        assertThat(allowed).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        Map<String, Object> payload = objectMapper.readValue(response.getContentAsString(), Map.class);
        assertThat(payload.get("code")).isEqualTo(JsonCorsProcessor.ERROR_CODE);
        assertThat((String) payload.get("message")).contains("CORS");
        assertThat((String) payload.get("hint")).contains("MOCK_CORS_ALLOWED_ORIGINS");
        assertThat((String) payload.get("hint")).doesNotContain("*:");
        assertThat(payload.get("allowedOrigins")).isEqualTo(List.of("http://localhost:5173"));
        assertThat(response.getContentAsString()).doesNotContain("Invalid CORS request");
    }

    @Test
    void allowedOriginStillGetsTheStandardHeaders() throws Exception {        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(List.of("http://localhost:4173"));
        config.setAllowCredentials(true);
        config.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));

        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = processor(true).processRequest(config, preflight("http://localhost:4173"), response);

        assertThat(allowed).isTrue();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isEqualTo("http://localhost:4173");
        assertThat(response.getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
    }

    /**
     * In an authenticated deployment a rejected page origin has to be fixable from the payload alone:
     * the exact origin to whitelist, the exact variable name, the restart requirement, and a pointer
     * to the write-up. Wildcards are never suggested.
     */
    @Test
    @SuppressWarnings("unchecked")
    void authModeRejectionQuotesTheOriginAndTheVariableToEdit() throws Exception {
        CorsConfiguration unlisted = new CorsConfiguration();
        unlisted.setAllowedMethods(List.of("GET"));
        unlisted.setAllowCredentials(true);

        MockHttpServletResponse raw = new MockHttpServletResponse();
        boolean allowed = processor(false).processRequest(unlisted,
                preflight("http://dev.example.com:8080"), raw);

        assertThat(allowed).isFalse();
        Map<String, Object> payload = objectMapper.readValue(raw.getContentAsString(), Map.class);
        assertThat(payload.get("rejectedOrigin")).isEqualTo("http://dev.example.com:8080");
        assertThat(payload.get("configKey")).isEqualTo(JsonCorsProcessor.CONFIG_KEY);
        assertThat((String) payload.get("message")).contains("MOCK_CORS_ALLOWED_ORIGINS");
        List<String> steps = (List<String>) payload.get("remediation");
        assertThat(steps).isNotEmpty();
        assertThat(String.join("\n", steps))
                .contains("http://dev.example.com:8080")
                .contains("MOCK_CORS_ALLOWED_ORIGINS=http://localhost:5173,http://dev.example.com:8080")
                .contains("重启后端");
        assertThat(steps).noneMatch(step -> step.contains(" * "));
        assertThat(payload.get("docs")).isEqualTo(JsonCorsProcessor.DOCS_ANCHOR);
    }

    /** Local mode already accepts any loopback port, so the fix there is same-origin proxying. */
    @Test
    @SuppressWarnings("unchecked")
    void localModeRejectionPointsAtTheVitePluginFirst() throws Exception {
        CorsConfiguration unlisted = new CorsConfiguration();
        unlisted.setAllowedMethods(List.of("GET"));
        unlisted.setAllowCredentials(true);

        MockHttpServletResponse raw = new MockHttpServletResponse();
        processor(true).processRequest(unlisted, preflight("http://192.168.1.20:5173"), raw);

        Map<String, Object> payload = objectMapper.readValue(raw.getContentAsString(), Map.class);
        List<String> steps = (List<String>) payload.get("remediation");
        assertThat(String.join("\n", steps)).contains("Vite 插件").contains("loopback");
        assertThat((String) payload.get("message")).contains("本机模式");
        assertThat(payload.get("loopbackOriginsAllowed")).isEqualTo(true);
    }
}
