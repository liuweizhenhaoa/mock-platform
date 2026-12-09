package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;

/**
 * Single place for the "no mocking in production" rule. Both the platform write paths and the
 * agent-facing read paths call into this class so a production environment can never create,
 * enable, serve or deliver mock behaviour, even if an older client still asks for it.
 */
public final class ProductionGuard {

    public static final String REASON = "PRODUCTION_ENVIRONMENT";

    private ProductionGuard() {
    }

    public static void requireMockAllowed(Environment environment) {
        requireMockAllowed(environment, "Mock");
    }

    public static void requireMockAllowed(Environment environment, String action) {
        if (environment != null && environment.isProduction()) {
            throw new IllegalArgumentException(
                    "生产环境禁止 " + action + "（环境 " + environment.getCode() + "）");
        }
    }
}
