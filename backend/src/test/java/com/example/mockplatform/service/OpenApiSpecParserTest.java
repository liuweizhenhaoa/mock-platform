package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.OpenApiImportPreview;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Parser-level tests: no Spring, no database. They pin the OpenAPI/Swagger 2 heuristics the
 * importer promises (status/media/sample selection, local refs, schema generation limits and
 * explicit unsupported cases).
 */
class OpenApiSpecParserTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static final String OPENAPI_JSON = """
            {
              "openapi": "3.0.3",
              "servers": [{"url": "https://api.example.com/v1"}],
              "paths": {
                "/users/{id}": {
                  "get": {
                    "operationId": "getUser",
                    "parameters": [
                      {"name": "id", "in": "path", "required": true, "schema": {"type": "string"}},
                      {"name": "verbose", "in": "query", "required": true, "schema": {"type": "boolean"}},
                      {"name": "X-Tenant", "in": "header", "required": true, "schema": {"type": "string"}},
                      {"name": "opt", "in": "query", "required": false, "schema": {"type": "string"}}
                    ],
                    "responses": {
                      "200": {
                        "description": "ok",
                        "headers": {
                          "X-Rate-Limit": {"schema": {"type": "integer", "default": 100}},
                          "Content-Type": {"schema": {"type": "string"}}
                        },
                        "content": {
                          "application/json": {
                            "example": {"id": 7, "name": "Ada"},
                            "schema": {"$ref": "#/components/schemas/User"}
                          }
                        }
                      }
                    }
                  },
                  "delete": {
                    "operationId": "deleteUser",
                    "responses": {"204": {"description": "gone"}}
                  },
                  "trace": {"responses": {}}
                },
                "/files/{id}.json": {
                  "get": {"responses": {"200": {"content": {"application/json": {"example": {}}}}}}
                },
                "/literal/*": {
                  "get": {"responses": {"200": {"content": {"application/json": {"example": {}}}}}}
                },
                "/binary": {
                  "get": {"responses": {"200": {"content": {
                    "application/octet-stream": {"schema": {"type": "string", "format": "binary"}}}}}}
                },
                "/multipart-response": {
                  "get": {"responses": {"200": {"content": {
                    "multipart/form-data": {"schema": {"type": "object"}}}}}}
                },
                "/xml-without-example": {
                  "get": {"responses": {"200": {"content": {
                    "application/xml": {"schema": {"type": "object"}}}}}}
                },
                "/example-ref": {
                  "get": {"responses": {"200": {"content": {"application/json": {
                    "examples": {"one": {"$ref": "#/components/examples/UserExample"}}}}}}}
                },
                "/external-example": {
                  "get": {"responses": {"200": {"content": {"application/json": {
                    "examples": {"one": {"externalValue": "https://example.com/x.json"}}}}}}}
                },
                "/schema-gen": {
                  "get": {"responses": {"201": {"description": "created", "content": {"application/json": {
                    "schema": {"$ref": "#/components/schemas/Order"}}}}}}
                },
                "/prefer-json": {
                  "get": {"responses": {
                    "200": {"description": "empty"},
                    "201": {"description": "created", "content": {"application/json": {"example": {"ok": true}}}}
                  }}
                },
                "/default-only": {
                  "get": {"responses": {"default": {"description": "fallback", "content": {
                    "application/json": {"example": {"ok": true}}}}}}
                },
                "/error-only": {
                  "get": {"responses": {"404": {"description": "nope"}}}
                },
                "/text": {
                  "get": {"responses": {"200": {"content": {
                    "text/html": {"example": "<b>hi</b>"},
                    "text/plain": {"example": "hello"}}}}}
                },
                "/strict-body": {
                  "post": {
                    "requestBody": {"required": true, "content": {"application/json": {
                      "schema": {"$ref": "#/components/schemas/CreateReq"}}}},
                    "responses": {"200": {"content": {"application/json": {"example": {"ok": true}}}}}
                  }
                },
                "/truncated": {
                  "get": {"responses": {"200": {"content": {"application/json": {"example": "%s"}}}}}
                }
              },
              "components": {
                "schemas": {
                  "User": {
                    "type": "object",
                    "required": ["id"],
                    "properties": {
                      "id": {"type": "integer", "minimum": 5},
                      "name": {"type": "string"},
                      "password": {"type": "string", "writeOnly": true},
                      "tag": {"type": "string", "readOnly": true},
                      "joined": {"type": "string", "format": "date-time"}
                    }
                  },
                  "Base": {
                    "type": "object",
                    "required": ["id"],
                    "properties": {
                      "id": {"type": "string", "format": "uuid"},
                      "status": {"type": "string", "enum": ["NEW", "DONE"]},
                      "kind": {"oneOf": [{"type": "string"}, {"type": "integer"}]}
                    }
                  },
                  "Order": {
                    "allOf": [
                      {"$ref": "#/components/schemas/Base"},
                      {"type": "object", "properties": {
                        "total": {"type": "number", "minimum": 0.5},
                        "items": {"type": "array", "minItems": 2,
                                  "items": {"$ref": "#/components/schemas/Item"}}
                      }}
                    ]
                  },
                  "Item": {"type": "object", "properties": {"sku": {"type": "string", "format": "email"}}},
                  "CreateReq": {
                    "type": "object",
                    "properties": {
                      "orderId": {"type": "string"},
                      "items": {"type": "array", "items": {"type": "string"}},
                      "meta": {"type": "object", "properties": {"x": {"type": "string"}}},
                      "amount": {"type": "number"},
                      "serverSide": {"type": "string", "readOnly": true}
                    }
                  }
                },
                "examples": {
                  "UserExample": {"value": {"id": 1, "name": "Example"}}
                }
              }
            }
            """.formatted("x".repeat(300_000));

    @Test
    void importsTheResponseSequenceExtensionAndIgnoresInvalidValues() throws Exception {
        String doc = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/orders": {
                      "post": {
                        "x-mock-sequence": {
                          "mode": "loop",
                          "steps": [
                            {"statusCode": 202, "responseBody": "{\\"state\\":\\"processing\\"}"},
                            {"statusCode": 200, "responseBody": "{\\"state\\":\\"done\\"}", "delayMs": 50}
                          ]
                        },
                        "responses": {"202": {"description": "accepted", "content": {
                          "application/json": {"example": {"state": "processing"}}}}}
                      }
                    },
                    "/invalid-sequence": {
                      "get": {
                        "x-mock-sequence": {"mode": "nope", "steps": [{"statusCode": 200}]},
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"ok": true}}}}}
                      }
                    }
                  }
                }
                """;

        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parse(doc,
                new OpenApiSpecParser.Options(false, false, false)));

        HttpRuleRequest orders = ops.get("POST /orders").rule();
        assertThat(orders.responseSequence()).isNotNull();
        assertThat(orders.responseSequence().mode()).isEqualTo("loop");
        assertThat(orders.responseSequence().steps()).hasSize(2);
        assertThat(orders.responseSequence().steps().get(1).delayMs()).isEqualTo(50);
        assertThat(ops.get("POST /orders").notes()).contains("x-mock-sequence");

        HttpRuleRequest invalid = ops.get("GET /invalid-sequence").rule();
        assertThat(invalid.responseSequence()).isNull();
        assertThat(ops.get("GET /invalid-sequence").notes()).contains("无法解析");
    }

    @Test
    void importsTheFaultExtensionAndIgnoresForeignOrInvalidValues() throws Exception {
        String doc = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/orders": {
                      "post": {
                        "x-mock-fault": {"mode": "timeout", "holdMs": 8000},
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"state": "processing"}}}}}
                      }
                    },
                    "/reset": {
                      "get": {
                        "x-mock-fault": {"mode": "RESET", "holdMs": 42000},
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"ok": true}}}}}
                      }
                    },
                    "/foreign": {
                      "get": {
                        "x-mock-fault": {"mode": "explode"},
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"ok": true}}}}}
                      }
                    }
                  }
                }
                """;

        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parse(doc,
                new OpenApiSpecParser.Options(false, false, false)));

        HttpRuleRequest orders = ops.get("POST /orders").rule();
        assertThat(orders.faultInjection()).isNotNull();
        assertThat(orders.faultInjection().mode()).isEqualTo("timeout");
        assertThat(orders.faultInjection().holdMs()).isEqualTo(8000);
        assertThat(ops.get("POST /orders").notes()).contains("x-mock-fault");

        // 断连没有挂起时长，导入时一并清掉，免得界面上出现「断连 + 42s」这种自相矛盾的配置。
        HttpRuleRequest reset = ops.get("GET /reset").rule();
        assertThat(reset.faultInjection().mode()).isEqualTo("reset");
        assertThat(reset.faultInjection().holdMs()).isNull();

        // 别人家的 x-mock-fault 不能把正常接口变成断连。
        assertThat(ops.get("GET /foreign").rule().faultInjection()).isNull();
        assertThat(ops.get("GET /foreign").notes()).contains("x-mock-fault");
        // 响应体本身不受影响，仍然按文档里的 example 生成。
        assertThat(ops.get("GET /foreign").rule().responseBody()).contains("ok");
    }

    @Test
    void importsTheMatchConditionsExtensionWithoutTouchingForeignParameters() throws Exception {
        String doc = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/pay": {
                      "post": {
                        "x-mock-match-conditions": [
                          {"source": "HEADER", "field": "X-Channel", "operator": "equals", "value": "blue"},
                          {"source": "BODY", "field": "order.amount", "operator": "equals", "value": 1000}
                        ],
                        "parameters": [
                          {"name": "X-Channel", "in": "header", "schema": {"type": "string"}}
                        ],
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"ok": true}}}}}
                      }
                    },
                    "/bad-conditions": {
                      "get": {
                        "x-mock-match-conditions": [
                          {"source": "BODY", "field": "order..amount", "operator": "equals", "value": 1}
                        ],
                        "responses": {"200": {"description": "ok", "content": {
                          "application/json": {"example": {"ok": true}}}}}
                      }
                    }
                  }
                }
                """;

        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parse(doc,
                new OpenApiSpecParser.Options(false, false, false)));

        HttpRuleRequest pay = ops.get("POST /pay").rule();
        assertThat(pay.matchConditions()).hasSize(2);
        assertThat(pay.matchConditions().get(0).source()).isEqualTo("HEADER");
        assertThat(pay.matchConditions().get(0).operator()).isEqualTo("equals");
        assertThat(pay.matchConditions().get(1).field()).isEqualTo("$.order.amount");
        // The foreign parameter is left alone when strict condition inference is disabled.
        assertThat(pay.matchHeaders()).isNull();
        assertThat(ops.get("POST /pay").notes()).contains("x-mock-match-conditions");

        HttpRuleRequest bad = ops.get("GET /bad-conditions").rule();
        assertThat(bad.matchConditions()).isEmpty();
        assertThat(ops.get("GET /bad-conditions").notes())
                .contains("x-mock-match-conditions").contains("不合法");
    }

    private OpenApiSpecParser.ParsedSpec parse(String json, OpenApiSpecParser.Options options) throws Exception {
        JsonNode root = JSON.readTree(json);
        return OpenApiSpecParser.parse(root, options);
    }

    private Map<String, OpenApiSpecParser.ParsedOperation> byKey(OpenApiSpecParser.ParsedSpec parsed) {
        return parsed.operations().stream()
                .collect(Collectors.toMap(OpenApiSpecParser.ParsedOperation::key, op -> op));
    }

    @Test
    void openApi3JsonParsesExamplesRefsAndUnsupportedCases() throws Exception {
        OpenApiSpecParser.ParsedSpec parsed = parse(OPENAPI_JSON,
                new OpenApiSpecParser.Options(false, true, false));
        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parsed);

        assertThat(parsed.specVersion()).isEqualTo("3.0.3");
        assertThat(parsed.basePath()).isEqualTo("/v1");
        assertThat(parsed.totalOperations()).isEqualTo(17);
        assertThat(parsed.warnings()).isEmpty();

        OpenApiSpecParser.ParsedOperation getUser = ops.get("GET /v1/users/{id}");
        assertThat(getUser).isNotNull();
        assertThat(getUser.status()).isEqualTo("new");
        assertThat(getUser.rule().statusCode()).isEqualTo(200);
        assertThat(getUser.rule().contentType()).isEqualTo("application/json");
        assertThat(getUser.rule().responseBody()).contains("\"Ada\"");
        assertThat(getUser.rule().matchQuery()).containsExactly(Map.entry("verbose", "*"));
        assertThat(getUser.rule().matchHeaders()).containsExactly(Map.entry("X-Tenant", "*"));
        assertThat(getUser.rule().bodyMatchType()).isEqualTo("NONE");
        assertThat(getUser.rule().responseHeaders())
                .containsEntry("X-Rate-Limit", List.of("100"))
                .doesNotContainKey("Content-Type");

        OpenApiSpecParser.ParsedOperation delete = ops.get("DELETE /v1/users/{id}");
        assertThat(delete.status()).isEqualTo("new");
        assertThat(delete.rule().statusCode()).isEqualTo(204);
        assertThat(delete.rule().responseBody()).isEmpty();
        assertThat(delete.sampleSource()).isEqualTo("none");

        assertThat(ops.get("TRACE /v1/users/{id}").status()).isEqualTo("unsupported");
        assertThat(ops.get("GET /v1/files/{id}.json").reason()).contains("段内占位");
        assertThat(ops.get("GET /v1/literal/*").reason()).contains("*");
        assertThat(ops.get("GET /v1/binary").reason()).contains("二进制");
        assertThat(ops.get("GET /v1/multipart-response").reason()).contains("multipart");
        assertThat(ops.get("GET /v1/xml-without-example").reason()).contains("XML");
        assertThat(ops.get("GET /v1/external-example").reason()).contains("externalValue");
        assertThat(ops.get("GET /v1/error-only").reason()).contains("4xx/5xx");

        OpenApiSpecParser.ParsedOperation refExample = ops.get("GET /v1/example-ref");
        assertThat(refExample.sampleSource()).isEqualTo("examples");
        assertThat(refExample.rule().responseBody()).contains("\"Example\"");

        OpenApiSpecParser.ParsedOperation generated = ops.get("GET /v1/schema-gen");
        assertThat(generated.rule().statusCode()).isEqualTo(201);
        JsonNode body = JSON.readTree(generated.rule().responseBody());
        assertThat(body.get("id").asText()).isEqualTo("00000000-0000-4000-8000-000000000000");
        assertThat(body.get("status").asText()).isEqualTo("NEW");
        assertThat(body.get("kind").isTextual()).isTrue();
        assertThat(body.get("total").asDouble()).isEqualTo(0.5);
        assertThat(body.get("items")).hasSize(2);
        assertThat(body.get("items").get(0).get("sku").asText()).isEqualTo("user@example.com");
        assertThat(generated.sampleSource()).isEqualTo("schema.generated");

        assertThat(ops.get("GET /v1/prefer-json").rule().statusCode()).isEqualTo(201);

        OpenApiSpecParser.ParsedOperation fallback = ops.get("GET /v1/default-only");
        assertThat(fallback.rule().statusCode()).isEqualTo(200);
        assertThat(fallback.notes()).contains("default");

        assertThat(ops.get("GET /v1/text").rule().contentType()).isEqualTo("text/plain");
        assertThat(ops.get("GET /v1/text").rule().responseBody()).isEqualTo("hello");

        OpenApiSpecParser.ParsedOperation strict = ops.get("POST /v1/strict-body");
        assertThat(strict.rule().bodyMatchType()).isEqualTo("JSON");
        JsonNode bodyFields = JSON.readTree(strict.rule().bodyMatchValue());
        assertThat(bodyFields.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("orderId", "amount");
        assertThat(bodyFields.has("items")).isFalse();
        assertThat(bodyFields.has("meta")).isFalse();
        assertThat(bodyFields.has("serverSide")).isFalse();

        OpenApiSpecParser.ParsedOperation truncated = ops.get("GET /v1/truncated");
        assertThat(truncated.sampleTruncated()).isTrue();
        assertThat(truncated.rule().responseBody()).isEqualTo("{}");
        assertThat(truncated.notes()).contains("256KB");
    }

    @Test
    void onlyWithExampleDropsSchemaOnlyOperations() throws Exception {
        OpenApiSpecParser.ParsedSpec parsed = parse(OPENAPI_JSON,
                new OpenApiSpecParser.Options(true, false, false));
        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parsed);
        assertThat(ops.get("GET /v1/users/{id}").status()).isEqualTo("new");
        assertThat(ops.get("GET /v1/schema-gen").status()).isEqualTo("unsupported");
        assertThat(ops.get("GET /v1/schema-gen").reason()).contains("仅导入带示例");
        assertThat(ops.get("GET /v1/default-only").status()).isEqualTo("new");
    }

    @Test
    void stripBasePathRemovesServerPath() throws Exception {
        OpenApiSpecParser.ParsedSpec parsed = parse(OPENAPI_JSON,
                new OpenApiSpecParser.Options(false, false, true));
        assertThat(parsed.basePath()).isEmpty();
        assertThat(byKey(parsed)).containsKey("GET /users/{id}");
    }

    @Test
    void schemaGenerationCoversFormatsAndDepthLimits() throws Exception {
        String doc = """
                {
                  "openapi": "3.0.0",
                  "paths": {
                    "/formats": {
                      "get": {"responses": {"200": {"content": {"application/json": {"schema": {
                        "type": "object",
                        "properties": {
                          "d": {"type": "string", "format": "date"},
                          "dt": {"type": "string", "format": "date-time"},
                          "u": {"type": "string", "format": "uuid"},
                          "e": {"type": "string", "format": "email"},
                          "uri": {"type": "string", "format": "uri"},
                          "pwd": {"type": "string", "format": "password"},
                          "b64": {"type": "string", "format": "byte"},
                          "minInt": {"type": "integer", "minimum": 3},
                          "minNum": {"type": "number", "minimum": 2.5},
                          "flag": {"type": "boolean"},
                          "list": {"type": "array", "items": {"type": "string"}}
                        }
                      }}}}}}
                    },
                    "/deep": {
                      "get": {"responses": {"200": {"content": {"application/json": {"schema": {
                        "type": "object", "properties": {
                          "a": {"type": "object", "properties": {
                            "b": {"type": "object", "properties": {
                              "c": {"type": "object", "properties": {
                                "d": {"type": "object", "properties": {
                                  "e": {"type": "object", "properties": {
                                    "f": {"type": "object", "properties": {
                                      "g": {"type": "string"}
                                    }}
                                  }}
                                }}
                              }}
                            }}
                          }}
                        }
                      }}}}}}
                    }
                  }
                }
                """;
        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parse(doc,
                new OpenApiSpecParser.Options(false, false, false)));
        JsonNode body = JSON.readTree(ops.get("GET /formats").rule().responseBody());
        assertThat(body.get("d").asText()).isEqualTo("2024-01-01");
        assertThat(body.get("dt").asText()).isEqualTo("2024-01-01T00:00:00Z");
        assertThat(body.get("u").asText()).startsWith("00000000-0000-4000");
        assertThat(body.get("e").asText()).isEqualTo("user@example.com");
        assertThat(body.get("uri").asText()).isEqualTo("https://example.com");
        assertThat(body.get("pwd").asText()).isEqualTo("********");
        assertThat(body.get("b64").asText()).isEqualTo("c2FtcGxl");
        assertThat(body.get("minInt").asLong()).isEqualTo(3);
        assertThat(body.get("minNum").asDouble()).isEqualTo(2.5);
        assertThat(body.get("flag").isBoolean()).isTrue();
        assertThat(body.get("list")).hasSize(1);

        OpenApiSpecParser.ParsedOperation deep = ops.get("GET /deep");
        assertThat(deep.sampleTruncated()).isTrue();
        assertThat(deep.notes()).contains("截断");
    }

    @Test
    void yamlDocumentIsSupported() throws Exception {
        String yaml = """
                openapi: 3.0.1
                servers:
                  - url: /base
                paths:
                  /ping:
                    get:
                      operationId: ping
                      responses:
                        '200':
                          description: ok
                          content:
                            application/json:
                              schema:
                                type: object
                                properties:
                                  pong:
                                    type: boolean
                """;
        JsonNode root = YAML.readTree(yaml);
        OpenApiSpecParser.ParsedSpec parsed = OpenApiSpecParser.parse(root,
                new OpenApiSpecParser.Options(false, false, false));
        OpenApiSpecParser.ParsedOperation op = parsed.operations().get(0);
        assertThat(op.key()).isEqualTo("GET /base/ping");
        assertThat(op.rule().responseBody()).isEqualTo("{\"pong\":false}");
    }

    @Test
    void swagger2UsesBasePathProducesAndDefinitions() throws Exception {
        String doc = """
                {
                  "swagger": "2.0",
                  "basePath": "/api",
                  "produces": ["application/json"],
                  "paths": {
                    "/pets/{petId}": {
                      "get": {
                        "operationId": "getPet",
                        "parameters": [
                          {"name": "petId", "in": "path", "required": true, "type": "string"},
                          {"name": "X-Trace", "in": "header", "required": true, "type": "string"}
                        ],
                        "responses": {
                          "200": {
                            "description": "ok",
                            "schema": {"$ref": "#/definitions/Pet"},
                            "headers": {"X-Total": {"type": "integer", "default": 3}}
                          }
                        }
                      }
                    },
                    "/echo": {
                      "post": {
                        "parameters": [
                          {"name": "body", "in": "body", "required": true, "schema": {
                            "type": "object",
                            "properties": {
                              "a": {"type": "string"},
                              "nested": {"type": "object"}
                            }
                          }}
                        ],
                        "responses": {
                          "201": {"description": "created", "schema": {
                            "type": "object", "properties": {"ok": {"type": "boolean"}}
                          }}
                        }
                      }
                    },
                    "/legacy-example": {
                      "get": {
                        "produces": ["text/plain"],
                        "responses": {
                          "200": {"description": "ok", "examples": {"text/plain": "pong"}}
                        }
                      }
                    }
                  },
                  "definitions": {
                    "Pet": {
                      "type": "object",
                      "required": ["name"],
                      "properties": {
                        "name": {"type": "string"},
                        "age": {"type": "integer"}
                      }
                    }
                  }
                }
                """;
        Map<String, OpenApiSpecParser.ParsedOperation> ops = byKey(parse(doc,
                new OpenApiSpecParser.Options(false, true, false)));
        assertThat(ops).containsKey("GET /api/pets/{petId}");
        OpenApiSpecParser.ParsedOperation pet = ops.get("GET /api/pets/{petId}");
        assertThat(pet.rule().contentType()).isEqualTo("application/json");
        assertThat(pet.rule().responseBody()).isEqualTo("{\"name\":\"string\",\"age\":0}");
        assertThat(pet.rule().matchHeaders()).containsEntry("X-Trace", "*");
        assertThat(pet.rule().responseHeaders()).containsEntry("X-Total", List.of("3"));

        OpenApiSpecParser.ParsedOperation echo = ops.get("POST /api/echo");
        assertThat(echo.rule().statusCode()).isEqualTo(201);
        assertThat(JSON.readTree(echo.rule().bodyMatchValue()).fieldNames())
                .toIterable().containsExactly("a");

        OpenApiSpecParser.ParsedOperation legacy = ops.get("GET /api/legacy-example");
        assertThat(legacy.rule().contentType()).isEqualTo("text/plain");
        assertThat(legacy.rule().responseBody()).isEqualTo("pong");
    }

    @Test
    void operationLimitReturnsStructuredError() throws Exception {
        StringBuilder paths = new StringBuilder("{");
        for (int index = 0; index < 251; index++) {
            if (index > 0) {
                paths.append(',');
            }
            paths.append('"').append("/p").append(index).append("\":{");
            String[] methods = {"get", "post", "put", "delete", "patch", "head", "options", "trace"};
            for (int m = 0; m < methods.length; m++) {
                if (m > 0) {
                    paths.append(',');
                }
                paths.append('"').append(methods[m]).append("\":{\"responses\":{}}");
            }
            paths.append('}');
        }
        paths.append('}');
        String doc = "{\"openapi\":\"3.0.0\",\"paths\":" + paths + "}";
        assertThatThrownBy(() -> parse(doc, new OpenApiSpecParser.Options(false, false, false)))
                .isInstanceOf(ImportException.class)
                .satisfies(error -> {
                    ImportException ex = (ImportException) error;
                    assertThat(ex.getCode()).isEqualTo("OPENAPI_TOO_MANY_OPERATIONS");
                    assertThat(ex.getStatus().value()).isEqualTo(400);
                    assertThat(ex.getErrors()).hasSize(1);
                    assertThat(ex.getMessage()).contains("2000");
                });
    }

    @Test
    void previewDtoKeepsStatusVocabulary() {
        // Guards the strings the frontend switches on.
        assertThat(OpenApiImportPreview.Row.class.getDeclaredFields())
                .extracting(java.lang.reflect.Field::getName)
                .contains("key", "method", "path", "name", "status", "reason", "statusCode",
                        "contentType", "sampleSource", "notes", "sampleTruncated", "rule");
    }
}
