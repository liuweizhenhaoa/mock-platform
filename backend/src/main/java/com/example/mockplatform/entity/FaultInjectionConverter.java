package com.example.mockplatform.entity;

import com.example.mockplatform.dto.FaultInjection;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import lombok.extern.slf4j.Slf4j;

import java.util.Locale;

/**
 * Stores the optional fault injection settings as JSON text. A malformed legacy value is treated as
 * "no fault" rather than failing the request: a broken row must never turn into a 500 for callers.
 */
@Slf4j
@Converter
public class FaultInjectionConverter implements AttributeConverter<FaultInjection, String> {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Override
    public String convertToDatabaseColumn(FaultInjection attribute) {
        if (attribute == null || !attribute.active()) {
            return null;
        }
        try {
            return MAPPER.writeValueAsString(attribute);
        } catch (Exception e) {
            throw new IllegalStateException("Unable to serialize fault injection", e);
        }
    }

    @Override
    public FaultInjection convertToEntityAttribute(String dbData) {
        if (dbData == null || dbData.isBlank()) {
            return null;
        }
        try {
            FaultInjection fault = MAPPER.readValue(dbData, FaultInjection.class);
            if (fault == null || !fault.active()) {
                return null;
            }
            // 只认服务端真正实现的两种模式：万一库里躺着别的构建写下的值，宁可当正常返回，
            // 也不要凭一个陌生字符串把真实流量打断（未知 mode 走到响应里会被误读成 reset）。
            String mode = fault.mode().trim().toLowerCase(Locale.ROOT);
            if (FaultInjection.MODE_TIMEOUT.equals(mode)) {
                return new FaultInjection(mode, fault.holdMs() == null
                        ? FaultInjection.DEFAULT_TIMEOUT_HOLD_MS
                        : fault.holdMs());
            }
            if (FaultInjection.MODE_RESET.equals(mode)) {
                return new FaultInjection(mode, null);
            }
            log.warn("Ignoring unsupported fault_injection mode: {}", fault.mode());
            return null;
        } catch (Exception e) {
            log.warn("Ignoring malformed fault_injection JSON: {}", e.getMessage());
            return null;
        }
    }
}
