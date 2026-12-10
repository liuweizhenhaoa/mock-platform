package com.example.mockplatform.common.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Accepts either {@code {"Header":["a","b"]}} (or a scalar value) or the string form of that
 * object for {@code Map<String, List<String>>} request fields such as {@code responseHeaders}.
 */
public class LenientStringListMapDeserializer extends JsonDeserializer<Map<String, List<String>>> {

    @Override
    public Map<String, List<String>> deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token == JsonToken.START_OBJECT) {
            Map<String, List<String>> result = new LinkedHashMap<>();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                parser.nextToken();
                result.put(name, readValues(parser, ctxt, name));
            }
            return result;
        }
        if (token == JsonToken.VALUE_STRING) {
            JsonNode node = LenientMapJson.asObject(parser.getText(), ctxt, Map.class);
            if (node == null) {
                return new LinkedHashMap<>();
            }
            Map<String, List<String>> result = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                result.put(entry.getKey(), nodeValues(entry.getValue(), ctxt, entry.getKey()));
            }
            return result;
        }
        return (Map<String, List<String>>) ctxt.handleUnexpectedToken(Map.class, parser);
    }

    private List<String> readValues(JsonParser parser, DeserializationContext ctxt, String field) throws IOException {
        List<String> values = new ArrayList<>();
        JsonToken token = parser.currentToken();
        if (token == JsonToken.START_ARRAY) {
            while (parser.nextToken() != JsonToken.END_ARRAY) {
                values.add(readScalar(parser, ctxt, field));
            }
            return values;
        }
        values.add(readScalar(parser, ctxt, field));
        return values;
    }

    private String readScalar(JsonParser parser, DeserializationContext ctxt, String field) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return "";
        }
        if (token.isScalarValue()) {
            return parser.getText();
        }
        throw (com.fasterxml.jackson.databind.JsonMappingException) ctxt.reportInputMismatch(
                Map.class, "%s 的值必须是字符串或字符串数组", field);
    }

    private List<String> nodeValues(JsonNode value, DeserializationContext ctxt, String field) throws IOException {
        List<String> values = new ArrayList<>();
        if (value != null && value.isArray()) {
            for (JsonNode item : value) {
                values.add(LenientMapJson.scalarText(item, ctxt, field));
            }
        } else {
            values.add(LenientMapJson.scalarText(value, ctxt, field));
        }
        return values;
    }
}
