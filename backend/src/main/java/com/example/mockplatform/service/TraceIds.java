package com.example.mockplatform.service;

import java.security.SecureRandom;

/**
 * Short correlation ids for one mock invocation. The id is returned to HTTP callers in the
 * {@code X-Mock-Trace-Id} response header and stored on the invocation log so the UI can jump
 * from a log entry to the exact request and back.
 */
public final class TraceIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private TraceIds() {
    }

    public static String next() {
        return "tr-" + Long.toString(System.currentTimeMillis(), 36)
                + "-" + Integer.toHexString(RANDOM.nextInt(0x100000));
    }
}
