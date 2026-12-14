package com.example.mockplatform.entity;

import com.example.mockplatform.dto.ResponseSequence;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import lombok.extern.slf4j.Slf4j;

/**
 * Stores the optional response sequence as JSON text. Malformed legacy values are treated as
 * "no sequence" so listing rules can never fail because of one bad row.
 */
@Slf4j
@Converter
public class ResponseSequenceConverter implements AttributeConverter<ResponseSequence, String> {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Override
    public String convertToDatabaseColumn(ResponseSequence attribute) {
        if (attribute == null || attribute.isEmpty()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(attribute);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize response sequence", e);
        }
    }

    @Override
    public ResponseSequence convertToEntityAttribute(String dbData) {
        if (dbData == null || dbData.isBlank()) {
            return null;
        }
        try {
            ResponseSequence sequence = MAPPER.readValue(dbData, ResponseSequence.class);
            return sequence == null || sequence.isEmpty() ? null : sequence;
        } catch (Exception e) {
            log.warn("Ignoring malformed response_sequence JSON: {}", e.getMessage());
            return null;
        }
    }
}
