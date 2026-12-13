package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PostmanCollectionConverterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void convertsCollectionFoldersRequestsAndSavedResponses() throws Exception {
        JsonNode collection = objectMapper.readTree("""
                {
                  "info": {
                    "_postman_id": "abc",
                    "name": "Demo Collection",
                    "schema": "https://schema.getpostman.com/json/collection/v2.1.0/collection.json"
                  },
                  "item": [
                    {
                      "name": "Users",
                      "item": [
                        {
                          "name": "Get user",
                          "request": {
                            "method": "GET",
                            "header": [
                              {"key": "X-Tenant", "value": "acme"},
                              {"key": "X-Mock-Env", "value": "dev"},
                              {"key": "Content-Type", "value": "application/json"}
                            ],
                            "url": {
                              "raw": "{{baseUrl}}/users/:id?tag=vip",
                              "path": ["users", ":id"],
                              "query": [{"key": "tag", "value": "vip"}]
                            }
                          },
                          "response": [
                            {
                              "name": "ok",
                              "code": 200,
                              "status": "OK",
                              "header": [{"key": "Content-Type", "value": "application/json"}],
                              "body": "{\\"id\\":1,\\"name\\":\\"Ada\\"}"
                            }
                          ]
                        }
                      ]
                    },
                    {
                      "name": "Create order",
                      "request": {
                        "method": "POST",
                        "header": [{"key": "X-Trace", "value": "t-1"}],
                        "url": "https://api.example.com/orders",
                        "body": {
                          "mode": "raw",
                          "raw": "{\\"amount\\":100}"
                        }
                      },
                      "response": [
                        {"code": 201, "status": "Created", "body": "{\\"id\\":9}"}
                      ]
                    }
                  ]
                }
                """);

        assertThat(PostmanCollectionConverter.isPostmanCollection(collection)).isTrue();
        JsonNode openApi = PostmanCollectionConverter.toOpenApi(collection);
        assertThat(openApi.path("openapi").asText()).isEqualTo("3.0.3");
        assertThat(openApi.path("paths").has("/users/{id}")).isTrue();
        JsonNode get = openApi.path("paths").path("/users/{id}").path("get");
        assertThat(get.path("parameters").toString()).contains("tag", "vip", "X-Tenant", "acme");
        assertThat(get.path("parameters").toString()).doesNotContain("X-Mock-Env");
        assertThat(get.path("responses").path("200").path("content").path("application/json")
                .path("example").path("name").asText()).isEqualTo("Ada");
        assertThat(openApi.path("paths").path("/orders").path("post")
                .path("responses").path("201").path("content").path("application/json")
                .path("example").path("id").asInt()).isEqualTo(9);

        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(openApi,
                new OpenApiSpecParser.Options(false, true, false));
        assertThat(parsed.operations()).hasSize(2);
        OpenApiSpecParser.ParsedOperation user = parsed.operations().stream()
                .filter(op -> "GET".equals(op.method())).findFirst().orElseThrow();
        assertThat(user.path()).isEqualTo("/users/{id}");
        assertThat(user.rule().matchQuery()).containsEntry("tag", "vip");
        assertThat(user.rule().responseBody()).contains("Ada");
        assertThat(user.rule().statusCode()).isEqualTo(200);
    }

    @Test
    void rejectsAnOpenApiDocumentAndAnEmptyCollection() throws Exception {
        JsonNode openApi = objectMapper.readTree("{\"openapi\":\"3.0.3\",\"paths\":{}}");
        assertThat(PostmanCollectionConverter.isPostmanCollection(openApi)).isFalse();

        JsonNode empty = objectMapper.readTree("""
                {"info":{"name":"Empty","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},"item":[]}
                """);
        assertThatThrownBy(() -> PostmanCollectionConverter.toOpenApi(empty))
                .isInstanceOf(ImportException.class)
                .hasMessageContaining("没有可导入的请求");
    }
}
