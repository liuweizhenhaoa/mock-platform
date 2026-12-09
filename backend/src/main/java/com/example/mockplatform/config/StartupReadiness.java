package com.example.mockplatform.config;

import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Tracks whether schema migrations and seed/backfill runners have completed.
 *
 * <p>Liveness ({@code /api/health}) is intentionally independent of this state: the HTTP server
 * can answer while an {@code ApplicationRunner} is still working. Readiness
 * ({@code /api/ready}) only flips after the runners finish, so orchestrators and startup scripts
 * do not send traffic or read seeded data too early.</p>
 */
@Component
public class StartupReadiness {

    public enum Phase {
        STARTING,
        MIGRATING,
        SEEDING,
        READY
    }

    private volatile Phase phase = Phase.STARTING;
    private volatile Instant readyAt;

    public void markMigrating() {
        phase = Phase.MIGRATING;
    }

    public void markSeeding() {
        phase = Phase.SEEDING;
    }

    public void markReady() {
        readyAt = Instant.now();
        phase = Phase.READY;
    }

    public boolean isReady() {
        return phase == Phase.READY;
    }

    public Phase getPhase() {
        return phase;
    }

    public Instant getReadyAt() {
        return readyAt;
    }
}
