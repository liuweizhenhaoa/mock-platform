package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenApiCoverageServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OpenApiImportService importService = mock(OpenApiImportService.class);
    private final HttpRuleService ruleService = mock(HttpRuleService.class);
    private final OpenApiCoverageService service = new OpenApiCoverageService(importService, ruleService);

    @Test
    void classifiesCoveredMissingDisabledExpiredAndExtraRules() throws Exception {
        JsonNode spec = objectMapper.readTree("""
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/users/{id}": {
                      "get": {"responses": {"200": {"description": "ok",
                        "content": {"application/json": {"example": {"id": 1}}}}}}
                    },
                    "/orders": {
                      "post": {"responses": {"200": {"description": "ok",
                        "content": {"application/json": {"example": {"ok": true}}}}}}
                    },
                    "/payments": {
                      "put": {"responses": {"200": {"description": "ok",
                        "content": {"application/json": {"example": {"ok": true}}}}}}
                    },
                    "/refunds": {
                      "delete": {"responses": {"200": {"description": "ok",
                        "content": {"application/json": {"example": {"ok": true}}}}}}
                    },
                    "/files/a/b/meta": {
                      "get": {"responses": {"200": {"description": "ok",
                        "content": {"application/json": {"example": {"size": 1}}}}}}
                    }
                  }
                }
                """);
        when(importService.parseDocument(any(byte[].class))).thenReturn(spec);

        Instant now = Instant.now();
        when(ruleService.list(9L, "dev")).thenReturn(List.of(
                rule(1L, "GET", "/users/{id}", true, null),
                rule(2L, "POST", "/orders", false, null),
                rule(3L, "PUT", "/payments", true, now.minus(1, ChronoUnit.DAYS)),
                rule(4L, "GET", "/legacy", true, null),
                rule(5L, "GET", "/files/**/meta", true, null)));

        Environment environment = new Environment();
        environment.setProjectId(9L);
        environment.setCode("dev");
        Map<String, Object> report = service.coverage(environment, new byte[]{1});

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        assertThat(summary).containsEntry("operations", 5)
                .containsEntry("covered", 2)
                .containsEntry("missing", 1)
                .containsEntry("disabled", 1)
                .containsEntry("expired", 1)
                .containsEntry("extraRules", 1)
                .containsEntry("coveragePercent", 40.0);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) report.get("rows");
        assertThat(rows).extracting(row -> row.get("status"))
                .containsExactlyInAnyOrder("covered", "disabled", "expired", "missing", "covered");
    }

    @Test
    void rulePathCoverageRespectsVariablesAndWildcards() {
        assertThat(OpenApiCoverageService.pathCovers("/users/{id}", "/users/{userId}")).isTrue();
        assertThat(OpenApiCoverageService.pathCovers("/users/*", "/users/{id}")).isTrue();
        assertThat(OpenApiCoverageService.pathCovers("/users/42", "/users/{id}")).isFalse();
        assertThat(OpenApiCoverageService.pathCovers("/files/**/meta", "/files/a/b/meta")).isTrue();
        assertThat(OpenApiCoverageService.pathCovers("/files/**/meta", "/files/a")).isFalse();
        assertThat(OpenApiCoverageService.pathCovers("/health", "/health")).isTrue();
    }

    private HttpMockRule rule(Long id, String method, String path, boolean enabled, Instant expiresAt) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setName(method + " " + path);
        rule.setMethod(method);
        rule.setPath(path);
        rule.setEnabled(enabled);
        rule.setExpiresAt(expiresAt);
        rule.setStatusCode(200);
        return rule;
    }
}
