package com.example.mockplatform.common.json;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Accepts either {@code {"Header":"value"}} or the string {@code "{\"Header\":\"value\"}"} for
 * {@code Map<String, String>} request fields. Invalid strings are reported as request-body
 * errors (400) with the field name in the reference chain, never as a 500.
 */
public class LenientStringMapDeserializer extends JsonDeserializer<Map<String, String>> {

    @Override
    public Map<String, String> deserialize(JsonParser parser, DeserializationContext ctxt) throws IOException {
        JsonToken token = parser.currentToken();
        if (token == JsonToken.VALUE_NULL) {
            return null;
        }
        if (token == JsonToken.START_OBJECT) {
            Map<String, String> result = new LinkedHashMap<>();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                String name = parser.currentName();
                parser.nextToken();
                result.put(name, readScalar(parser, ctxt, name));
            }
            return result;
        }
        if (token == JsonToken.VALUE_STRING) {
            JsonNode node = LenientMapJson.asObject(parser.getText(), ctxt, Map.class);
            if (node == null) {
                return new LinkedHashMap<>();
            }
            Map<String, String> result = new LinkedHashMap<>();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                result.put(entry.getKey(),
                        LenientMapJson.scalarText(entry.getValue(), ctxt, entry.getKey()));
            }
            return result;
        }
        return (Map<String, String>) ctxt.handleUnexpectedToken(Map.class, parser);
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
                Map.class, "%s 的值必须是字符串", field);
    }
}
