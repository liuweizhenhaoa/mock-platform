package com.example.mockplatform.service;

import com.example.mockplatform.dto.FaultInjection;

import java.util.Locale;

/**
 * Validation and normalisation for connection-level fault injection. Shared by the rule editor, the
 * batch wizard, OpenAPI import/export and the mock runtime so every entry point applies the same
 * limits and the same vocabulary.
 *
 * <p>The fault always applies <em>after</em> a rule matched and <em>before</em> the response reaches
 * the caller: matching, priority, Case selection and the response sequence keep behaving exactly as
 * they do without a fault, and {@code delayMs} (「慢 N 秒」) still runs first.</p>
 */
public final class FaultInjectionSupport {

    /** Response header naming the injected fault, so callers and the console see the same truth. */
    public static final String HEADER = "X-Mock-Fault";
    /** Response header reporting how long a {@code timeout} fault held the connection silent. */
    public static final String HOLD_HEADER = "X-Mock-Fault-Hold-Ms";

    private FaultInjectionSupport() {
    }

    /**
     * Null / {@code none} means "no fault" and normalises to null so every storage layer can tell
     * "off" apart from a real setting. Unknown modes or an out-of-range hold time are rejected.
     */
    public static FaultInjection normalize(FaultInjection input) {
        if (input == null || input.mode() == null || input.mode().isBlank()) {
            return null;
        }
        String mode = input.mode().trim().toLowerCase(Locale.ROOT);
        if (FaultInjection.MODE_NONE.equals(mode)) {
            return null;
        }
        if (!FaultInjection.MODE_TIMEOUT.equals(mode) && !FaultInjection.MODE_RESET.equals(mode)) {
            throw new IllegalArgumentException("故障注入只支持 none（正常返回）、timeout"
                    + "（挂起一段时间后中断连接）或 reset（立即中断连接）");
        }
        if (FaultInjection.MODE_RESET.equals(mode)) {
            // A reset never waits, so a stored hold time would only confuse the console and the log.
            return new FaultInjection(mode, null);
        }
        int holdMs = input.holdMs() == null ? FaultInjection.DEFAULT_TIMEOUT_HOLD_MS : input.holdMs();
        if (holdMs < FaultInjection.MIN_HOLD_MS || holdMs > FaultInjection.MAX_HOLD_MS) {
            throw new IllegalArgumentException("超时挂起时长需在 " + FaultInjection.MIN_HOLD_MS + "-"
                    + FaultInjection.MAX_HOLD_MS + " 毫秒之间");
        }
        return new FaultInjection(mode, holdMs);
    }

    /** Hold time actually applied for a {@code timeout} fault; a reset never holds. */
    public static int holdMsOf(FaultInjection fault) {
        if (fault == null || !FaultInjection.MODE_TIMEOUT.equals(fault.mode())) {
            return 0;
        }
        return fault.holdMs() == null ? FaultInjection.DEFAULT_TIMEOUT_HOLD_MS : fault.holdMs();
    }

    /**
     * Step-level variant used by response sequences. Unlike {@link #normalize} it <em>keeps</em>
     * an explicit {@code none}: "follow the rule" (null), "answer normally" (none) and "inject
     * this fault" are three different answers for one step, and collapsing none to null would
     * erase the middle one.
     */
    public static FaultInjection normalizeForStep(FaultInjection input) {
        if (input == null || input.mode() == null || input.mode().isBlank()) {
            return null;
        }
        String mode = input.mode().trim().toLowerCase(Locale.ROOT);
        if (FaultInjection.MODE_NONE.equals(mode)) {
            return new FaultInjection(FaultInjection.MODE_NONE, null);
        }
        return normalize(input);
    }

    /** Short Chinese label used by the invocation log and the console. */
    public static String label(FaultInjection fault) {
        if (fault == null) {
            return "正常";
        }
        return switch (fault.mode() == null ? "" : fault.mode().toLowerCase(Locale.ROOT)) {
            case FaultInjection.MODE_TIMEOUT -> "超时中断";
            case FaultInjection.MODE_RESET -> "连接断开";
            default -> "正常";
        };
    }
}
