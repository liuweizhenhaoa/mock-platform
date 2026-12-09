package com.example.mockagent;

/**
 * Central "may this JVM mock?" gate shared by method mocks and outbound HTTP rewriting.
 *
 * <p>The platform reports {@code X-Mock-Allowed: false} for production environments. Each rule
 * source (method rules, HTTP rules) records its own verdict so a source that was never fetched
 * (for example an older platform without {@code /api/agent/http-rules}) does not poison the gate.
 * When a source says "not allowed" the corresponding rule cache is cleared; the gate additionally
 * short-circuits any interceptor before it looks at rules, so even a stale entry can never apply.
 */
public final class MockGate {

    private static volatile boolean methodAllowed = true;
    private static volatile boolean httpAllowed = true;
    private static volatile String reason;

    private MockGate() {
    }

    public static void methodVerdict(boolean allowed, String why) {
        methodAllowed = allowed;
        updateReason(allowed, why);
    }

    public static void httpVerdict(boolean allowed, String why) {
        httpAllowed = allowed;
        updateReason(allowed, why);
    }

    private static void updateReason(boolean allowed, String why) {
        if (!allowed && why != null && !why.isBlank()) {
            reason = why;
        } else if (isAllowed()) {
            reason = null;
        }
    }

    public static boolean isAllowed() {
        return methodAllowed && httpAllowed;
    }

    public static String reason() {
        return isAllowed() ? null : reason;
    }

    /** Test hook: restores the default (allowed) state. */
    public static void resetForTests() {
        methodAllowed = true;
        httpAllowed = true;
        reason = null;
    }
}
