package com.example.mockplatform.security;

import com.example.mockplatform.service.AccountService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.filter.CorsFilter;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AccountService accountService,
                                                       PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(accountService);
        provider.setPasswordEncoder(passwordEncoder);
        return new ProviderManager(provider);
    }

    @Bean
    public SecurityContextRepository securityContextRepository() {
        return new HttpSessionSecurityContextRepository();
    }

    @Bean
    public List<String> allowedCorsOrigins(
            @Value("${mock.cors.allowed-origins:http://localhost:5173,http://127.0.0.1:5173}") String allowedOrigins) {
        return Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(value -> !value.isEmpty())
                .toList();
    }

    @Bean
    public MockCorsConfigurationSource corsConfigurationSource(List<String> origins, AuthMode authMode) {
        CorsConfiguration template = new CorsConfiguration();
        template.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS"));
        template.setAllowedHeaders(List.of("*"));
        template.setExposedHeaders(List.of("Content-Disposition", "X-Export-Count", "X-Export-Truncated",
                // Mock execution evidence must be readable by the browser test runner, otherwise
                // the UI cannot show which rule answered or how long the injected delay was.
                "X-Mock-Rule-Id", "X-Mock-Delay-Ms", "X-Mock-Result", "X-Mock-Match-Mode",
                "X-Mock-Trace-Id", "X-Mock-Rule-Version", "X-Mock-Case",
                "X-Mock-Miss-Reason", "X-Mock-Candidate-Count"));
        template.setMaxAge(3600L);
        MockCorsConfigurationSource source = new MockCorsConfigurationSource(
                template, origins, authMode.isLocalMode());
        log.info("CORS allowed origins: {}{}", origins,
                authMode.isLocalMode() ? " + any loopback port (local single-user mode)" : "");
        return source;
    }

    @Bean
    public CorsFilter corsFilter(MockCorsConfigurationSource corsConfigurationSource,
                                 ObjectMapper objectMapper) {
        CorsFilter filter = new CorsFilter(corsConfigurationSource);
        filter.setCorsProcessor(new JsonCorsProcessor(objectMapper, () -> corsConfigurationSource));
        return filter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   SecurityContextRepository securityContextRepository,
                                                   AccountService accountService,
                                                   AuthMode authMode,
                                                   List<String> allowedCorsOrigins,
                                                   CorsFilter corsFilter,
                                                   ObjectMapper objectMapper) throws Exception {
        http
                // Local mode rejects proxy/forwarded traffic before anything else can run.
                .addFilterBefore(new LocalModeGuardFilter(authMode, objectMapper),
                        SecurityContextHolderFilter.class)
                // CSRF via SameSite=Lax cookies is reinforced by an explicit Origin check.
                // Run before CORS so rejected cross-site writes get the structured error code.
                .addFilterBefore(new SameOriginFilter(allowedCorsOrigins, objectMapper),
                        CorsFilter.class)
                // Own CorsFilter (instead of http.cors()) so a rejection answers with a readable
                // JSON payload rather than the container's bare "Invalid CORS request".
                .addFilterBefore(corsFilter, CsrfFilter.class)
                .addFilterAfter(new LocalIdentityFilter(authMode), SecurityContextHolderFilter.class)
                .csrf(AbstractHttpConfigurer::disable)
                .cors(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable);

        if (authMode.isEnabled()) {
            http
                    .securityContext(context -> context
                            .securityContextRepository(securityContextRepository)
                            .requireExplicitSave(true))
                    .sessionManagement(session -> session
                            .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                    .addFilterBefore(new PasswordChangeRequiredFilter(accountService, objectMapper),
                            AuthorizationFilter.class)
                    .authorizeHttpRequests(auth -> auth
                            .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                            .requestMatchers("/api/health", "/api/ready", "/api/self-check", "/api/auth/login", "/api/auth/me").permitAll()
                            .requestMatchers("/mock/**").permitAll()
                            // WebSocket mock（R43）与 /mock 同一信任边界：环境编码在 URL 段里。
                            .requestMatchers("/mock-ws/**").permitAll()
                            // Agent endpoints are registration-based, not session based: they declare
                            // project/environment and no credential is required.
                            .requestMatchers("/api/agent/**").permitAll()
                            // Frontend bootstrap config is read-only and selected by project/env,
                            // matching the tokenless /mock entry it describes.
                            .requestMatchers("/api/mock-client/**").permitAll()
                            .anyRequest().authenticated());
        } else {
            // Local single-user mode: every endpoint is reachable as the fixed local identity.
            // The identity is per-request only: a stateless chain avoids creating a session (and a
            // JSESSIONID cookie) on every API/mock response, which would also leak extra Set-Cookie
            // headers into mocked responses. The LocalModeGuardFilter and LocalIdentityFilter carry
            // the safety/identity rules.
            http
                    .securityContext(context -> context
                            .securityContextRepository(new RequestAttributeSecurityContextRepository())
                            .requireExplicitSave(true))
                    .sessionManagement(session -> session
                            .sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth.anyRequest().permitAll());
        }

        http.exceptionHandling(ex -> ex
                .authenticationEntryPoint((request, response, authException) ->
                        writeError(response, objectMapper, 401, "Unauthorized"))
                .accessDeniedHandler((request, response, accessDeniedException) ->
                        writeError(response, objectMapper, 403, "Forbidden")));
        return http.build();
    }

    private void writeError(HttpServletResponse response, ObjectMapper objectMapper,
                            int status, String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", status);
        payload.put("message", message);
        objectMapper.writeValue(response.getWriter(), payload);
    }
}
