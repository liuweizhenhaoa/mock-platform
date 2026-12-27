package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.entity.FaultInjectionConverter;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fault injection is deliberately narrow: 慢 stays on the existing {@code delayMs} field, so only
 * {@code timeout} and {@code reset} are new states, and both must survive the storage round trip
 * unchanged. Every entry point (rule editor, batch wizard, OpenAPI import, portable bundle) normalises
 * through here, so these limits are the platform's limits.
 */
class FaultInjectionSupportTest {

    private final FaultInjectionConverter converter = new FaultInjectionConverter();

    @Test
    void absentAndNoneMeanNormalResponses() {
        assertThat(FaultInjectionSupport.normalize(null)).isNull();
        assertThat(FaultInjectionSupport.normalize(new FaultInjection(null, null))).isNull();
        assertThat(FaultInjectionSupport.normalize(new FaultInjection("  ", 5000))).isNull();
        assertThat(FaultInjectionSupport.normalize(new FaultInjection("none", 5000))).isNull();
        // "none" with a leftover hold time must not be stored as an active fault.
        assertThat(converter.convertToDatabaseColumn(new FaultInjection("none", 5000))).isNull();
    }

    @Test
    void modesAreCaseInsensitiveAndTrimmed() {
        assertThat(FaultInjectionSupport.normalize(new FaultInjection(" RESET ", 9000)))
                .isEqualTo(new FaultInjection("reset", null));
        assertThat(FaultInjectionSupport.normalize(new FaultInjection("TimeOut", null)))
                .isEqualTo(new FaultInjection("timeout", FaultInjection.DEFAULT_TIMEOUT_HOLD_MS));
    }

    @Test
    void resetNeverCarriesAHoldTime() {
        // A reset answers (breaks) immediately; keeping a hold number here would make the console lie.
        FaultInjection reset = FaultInjectionSupport.normalize(new FaultInjection("reset", 20000));
        assertThat(reset.mode()).isEqualTo("reset");
        assertThat(reset.holdMs()).isNull();
        assertThat(FaultInjectionSupport.holdMsOf(reset)).isZero();
    }

    @Test
    void timeoutHoldIsValidatedInTheSameRangeTheEditorOffers() {
        assertThat(FaultInjectionSupport.holdMsOf(new FaultInjection("timeout", 8000))).isEqualTo(8000);
        assertThat(FaultInjectionSupport.holdMsOf(new FaultInjection("timeout", null)))
                .isEqualTo(FaultInjection.DEFAULT_TIMEOUT_HOLD_MS);
        assertThatThrownBy(() -> FaultInjectionSupport.normalize(new FaultInjection("timeout", 999)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("超时挂起时长需在 1000-60000 毫秒之间");
        assertThatThrownBy(() -> FaultInjectionSupport.normalize(new FaultInjection("timeout", 60001)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("1000-60000");
        assertThatThrownBy(() -> FaultInjectionSupport.normalize(new FaultInjection("explode", null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("故障注入只支持 none");
    }

    @Test
    void labelsTellTheCallerWhatWillHappen() {
        assertThat(FaultInjectionSupport.label(null)).isEqualTo("正常");
        assertThat(FaultInjectionSupport.label(new FaultInjection("none", null))).isEqualTo("正常");
        assertThat(FaultInjectionSupport.label(new FaultInjection("timeout", 15000))).isEqualTo("超时中断");
        assertThat(FaultInjectionSupport.label(new FaultInjection("reset", null))).isEqualTo("连接断开");
    }

    @Test
    void converterRoundTripsAndDegradesBadRowsToNormal() {
        String json = converter.convertToDatabaseColumn(new FaultInjection("timeout", 12000));
        assertThat(json).contains("\"timeout\"").contains("12000");
        assertThat(converter.convertToEntityAttribute(json))
                .isEqualTo(new FaultInjection("timeout", 12000));
        assertThat(converter.convertToEntityAttribute(null)).isNull();
        assertThat(converter.convertToEntityAttribute("")).isNull();
        // A row written by an older/unknown build must never turn into a 500 for real traffic.
        assertThat(converter.convertToEntityAttribute("{oops")).isNull();
        assertThat(converter.convertToEntityAttribute("{\"mode\":\"drop-connection\"}")).isNull();
    }

    @Test
    void activeIsTheSingleSourceOfTruthForStoring() {
        assertThat(new FaultInjection("timeout", 5000).active()).isTrue();
        assertThat(new FaultInjection("reset", null).active()).isTrue();
        assertThat(new FaultInjection("none", null).active()).isFalse();
        assertThat(new FaultInjection("  ", null).active()).isFalse();
        assertThat(new FaultInjection(null, null).active()).isFalse();
    }
}
