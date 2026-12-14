package com.example.mockplatform.entity;

import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.dto.ResponseStep;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ResponseSequenceConverterTest {

    private final ResponseSequenceConverter converter = new ResponseSequenceConverter();

    @Test
    void roundTripsWithoutLeakingDerivedPropertiesIntoJson() {
        ResponseSequence sequence = new ResponseSequence("loop", List.of(
                new ResponseStep(202, "application/json", "{\"state\":\"processing\"}", null, 100),
                new ResponseStep(200, null, "{\"state\":\"done\"}", null, null)));

        String stored = converter.convertToDatabaseColumn(sequence);
        assertThat(stored).doesNotContain("\"empty\"");

        ResponseSequence restored = converter.convertToEntityAttribute(stored);
        assertThat(restored).isEqualTo(sequence);
    }

    @Test
    void toleratesUnknownFieldsFromOlderRows() {
        String legacy = "{\"mode\":\"last\",\"empty\":false,\"steps\":["
                + "{\"statusCode\":200,\"responseBody\":\"{}\"}]}";

        ResponseSequence restored = converter.convertToEntityAttribute(legacy);

        assertThat(restored.mode()).isEqualTo("last");
        assertThat(restored.steps()).hasSize(1);
    }

    @Test
    void treatsBlankAndMalformedDataAsNoSequence() {
        assertThat(converter.convertToDatabaseColumn(null)).isNull();
        assertThat(converter.convertToEntityAttribute(" ")).isNull();
        assertThat(converter.convertToEntityAttribute("not-json")).isNull();
    }
}
