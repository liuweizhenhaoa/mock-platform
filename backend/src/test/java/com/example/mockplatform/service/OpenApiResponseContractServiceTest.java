package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenApiResponseContractServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OpenApiImportService importService = mock(OpenApiImportService.class);
    private final HttpRuleService ruleService = mock(HttpRuleService.class);
    private final OpenApiResponseContractService service =
            new OpenApiResponseContractService(importService, ruleService);

    @Test
    void validatesMatchedRulesAndReportsHumanReadableFieldErrors() throws Exception {
        JsonNode document = objectMapper.readTree("""
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/users/{id}": {
                      "get": {
                        "responses": {
                          "200": {
                            "content": {
                              "application/json": {
                                "schema": {"$ref": "#/components/schemas/User"}
                              }
                            }
                          }
                        }
                      }
                    },
                    "/orders": {
                      "post": {
                        "responses": {
                          "200": {
                            "content": {
                              "application/json": {
                                "schema": {"$ref": "#/components/schemas/Order"}
                              }
                            }
                          }
                        }
                      }
                    }
                  },
                  "components": {
                    "schemas": {
                      "User": {
                        "type": "object",
                        "required": ["id", "name", "createdAt"],
                        "properties": {
                          "id": {"type": "integer"},
                          "name": {"type": "string"},
                          "status": {"type": "string", "enum": ["ACTIVE", "DISABLED"]},
                          "createdAt": {"type": "string", "format": "date-time"},
                          "tags": {"type": "array", "items": {"type": "string"}},
                          "profile": {"type": "object", "nullable": true}
                        }
                      },
                      "Order": {
                        "type": "object",
                        "required": ["amount", "status", "note"],
                        "properties": {
                          "id": {"type": "string", "format": "uuid"},
                          "amount": {"type": "number"},
                          "status": {"type": "string", "enum": ["PAID", "PENDING"]},
                          "due": {"type": "string", "format": "date"},
                          "items": {
                            "type": "array",
                            "items": {
                              "type": "object",
                              "required": ["sku"],
                              "properties": {"sku": {"type": "string"}}
                            }
                          }
                        }
                      }
                    }
                  }
                }
                """);
        when(importService.parseDocument(any(byte[].class))).thenReturn(document);

        when(ruleService.list(9L, "dev")).thenReturn(List.of(
                rule(1L, "GET", "/users/{id}", """
                        {"id":1,"name":"alice","status":"ACTIVE",
                         "createdAt":"2024-01-01T00:00:00Z","tags":["x"],"profile":null}
                        """),
                rule(2L, "POST", "/orders", """
                        {"id":"not-a-uuid","amount":"12","status":"UNKNOWN",
                         "due":"2024-13-40","items":[{"sku":5},{"sku":"ok"}]}
                        """)));

        Environment environment = new Environment();
        environment.setProjectId(9L);
        environment.setCode("dev");
        Map<String, Object> report = service.validate(environment, new byte[]{1});

        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        assertThat(summary).containsEntry("rules", 2)
                .containsEntry("checked", 2)
                .containsEntry("valid", 1)
                .containsEntry("invalid", 1)
                .containsEntry("skipped", 0);
        assertThat((Integer) summary.get("issues")).isGreaterThanOrEqualTo(5);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) report.get("rows");
        assertThat(rows).extracting(row -> row.get("status"))
                .containsExactlyInAnyOrder("valid", "invalid");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> issues = (List<Map<String, Object>>) report.get("issues");
        assertThat(issues).extracting(issue -> issue.get("field"))
                .contains("$.amount", "$.status", "$.due", "$.id", "$.items[0].sku",
                        "$.note");
        assertThat(issues).filteredOn(issue -> "$.amount".equals(issue.get("field")))
                .singleElement()
                .satisfies(issue -> assertThat(issue.get("message").toString())
                        .contains("number").contains("string"));
        assertThat(issues).filteredOn(issue -> "$.status".equals(issue.get("field")))
                .singleElement()
                .satisfies(issue -> assertThat(issue.get("message").toString())
                        .contains("不在枚举"));
        assertThat(issues).filteredOn(issue -> "$.note".equals(issue.get("field")))
                .singleElement()
                .satisfies(issue -> assertThat(issue.get("keyword")).isEqualTo("required"));
    }

    @Test
    void skipsTemplatedBodiesAndNonJsonRulesWithoutFailingTheReport() throws Exception {
        JsonNode document = objectMapper.readTree("""
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/templated": {"get": {"responses": {"200": {"content": {
                      "application/json": {"schema": {"type": "object"}}}}}}},
                    "/text": {"get": {"responses": {"200": {"content": {
                      "text/plain": {"schema": {"type": "string"}}}}}}}
                  }
                }
                """);
        when(importService.parseDocument(any(byte[].class))).thenReturn(document);
        HttpMockRule templated = rule(1L, "GET", "/templated", "{\"id\":\"{{random.uuid}}\"}");
        HttpMockRule text = rule(2L, "GET", "/text", "plain");
        text.setContentType("text/plain");
        when(ruleService.list(9L, "dev")).thenReturn(List.of(templated, text));

        Environment environment = new Environment();
        environment.setProjectId(9L);
        environment.setCode("dev");
        Map<String, Object> report = service.validate(environment, new byte[]{1});

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) report.get("rows");
        assertThat(rows).extracting(row -> row.get("status"))
                .containsOnly("skipped");
        assertThat(rows).extracting(row -> row.get("message").toString())
                .anySatisfy(message -> assertThat(message).contains("模板变量"));
        assertThat(rows).extracting(row -> row.get("message").toString())
                .anySatisfy(message -> assertThat(message).contains("非 JSON"));
    }

    @Test
    void validatorChecksNestedArraysEnumsNullabilityAndFormats() throws Exception {
        JsonNode schema = objectMapper.readTree("""
                {
                  "type": "object",
                  "required": ["name", "tags"],
                  "properties": {
                    "name": {"type": "string"},
                    "tags": {"type": "array", "items": {"type": "string"}},
                    "count": {"type": "integer"},
                    "status": {"type": "string", "enum": ["ON", "OFF"]},
                    "uuid": {"type": "string", "format": "uuid"},
                    "date": {"type": "string", "format": "date"},
                    "profile": {"type": "object", "nullable": true},
                    "nested": {
                      "type": "object",
                      "required": ["sku"],
                      "properties": {"sku": {"type": "string"}}
                    }
                  }
                }
                """);
        JsonNode value = objectMapper.readTree("""
                {"tags":["ok",1],"count":"2","status":"MAYBE",
                 "uuid":"xyz","date":"2024-99-01","profile":null,
                 "nested":{"sku":7}}
                """);

        OpenApiSchemaValidator.Result result =
                OpenApiSchemaValidator.validate(schema, schema, value);

        assertThat(result.issues()).extracting(OpenApiSchemaValidator.Issue::field)
                .contains("$.name", "$.tags[1]", "$.count", "$.status",
                        "$.uuid", "$.date", "$.nested.sku");
        assertThat(result.issues()).extracting(OpenApiSchemaValidator.Issue::keyword)
                .contains("required", "type", "enum", "format");
        assertThat(result.issues()).noneMatch(issue -> "$.profile".equals(issue.field()));
    }

    private HttpMockRule rule(Long id, String method, String path, String body) {
        HttpMockRule rule = new HttpMockRule();
        rule.setId(id);
        rule.setName(method + " " + path);
        rule.setMethod(method);
        rule.setPath(path);
        rule.setStatusCode(200);
        rule.setContentType("application/json");
        rule.setResponseBody(body);
        rule.setEnabled(true);
        return rule;
    }
}
