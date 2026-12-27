package com.example.mockplatform.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * Optional connection-level failure that a matched rule injects <em>after</em> the rule hit and
 * <em>before</em> the response body reaches the caller. {@code timeout} keeps the connection open and
 * silent for {@code holdMs} and then breaks it, so the caller trips its own read timeout first;
 * {@code reset} breaks the connection immediately. A null rule value (or {@code none}) answers
 * normally.
 *
 * <p>Slow responses deliberately stay on the existing {@code delayMs} field: one knob per behaviour
 * keeps the runtime, the console presets and the invocation log agreeing with each other.</p>
 */
public record FaultInjection(String mode, Integer holdMs) {

    public static final String MODE_NONE = "none";
    public static final String MODE_TIMEOUT = "timeout";
    public static final String MODE_RESET = "reset";

    /** Long enough that most callers time out first, short enough to never pin a worker for long. */
    public static final int DEFAULT_TIMEOUT_HOLD_MS = 15000;
    public static final int MIN_HOLD_MS = 1000;
    public static final int MAX_HOLD_MS = 60000;

    /**
     * True when this value asks the runtime to break the connection. A blank mode means "no fault" as
     * well: an editor that clears the selection must not leave a half-written row behind.
     */
    @JsonIgnore
    public boolean active() {
        return mode != null && !mode.isBlank() && !MODE_NONE.equalsIgnoreCase(mode.trim());
    }
}
