package com.example.mockplatform.service;

import com.example.mockplatform.entity.RequestIdempotency;
import com.example.mockplatform.repository.RequestIdempotencyRepository;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Opt-in request idempotency for HTTP mocks.
 *
 * <p>Only requests carrying an {@code Idempotency-Key} reach this service. A
 * unique {@code (project_id, environment, idem_key)} row is committed before
 * rules run, so concurrent requests across instances execute exactly once.
 * The owner renews a lease; an expired lease may be taken over in place and
 * {@code attempt} increments. Completed rows replay the stored response.</p>
 */
@Slf4j
@Service
public class RequestIdempotencyService {

    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    public static final String REPLAY_HEADER = "X-Mock-Idempotent-Replay";
    public static final String ATTEMPT_HEADER = "X-Mock-Idempotency-Attempt";
    private static final int MAX_KEY_LENGTH = 200;

    private final RequestIdempotencyRepository repository;
    private final JsonSupport jsonSupport;
    private final TransactionTemplate transaction;
    private final long ttlHours;
    private final long waitMillis;
    private final long leaseMillis;
    private final long heartbeatMillis;
    private final String instanceId;
    private final ScheduledExecutorService scheduler;

    public RequestIdempotencyService(RequestIdempotencyRepository repository,
                                     JsonSupport jsonSupport,
                                     PlatformTransactionManager transactionManager,
                                     Environment environment,
                                     @Value("${mock.idempotency.ttl-hours:24}") long ttlHours,
                                     @Value("${mock.idempotency.wait-seconds:5}") double waitSeconds,
                                     @Value("${mock.idempotency.lease-seconds:90}") double leaseSeconds,
                                     @Value("${mock.idempotency.heartbeat-seconds:30}") double heartbeatSeconds) {
        this.repository = repository;
        this.jsonSupport = jsonSupport;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.instanceId = LogService.resolveInstanceId(environment);
        this.ttlHours = Math.max(1, ttlHours);
        this.waitMillis = Math.max(0, Math.round(waitSeconds * 1000));
        this.leaseMillis = Math.max(1000, Math.round(leaseSeconds * 1000));
        long configuredBeat = Math.max(100, Math.round(heartbeatSeconds * 1000));
        // A heartbeat must be strictly shorter than the lease or a live owner
        // could be taken over between renewals.
        this.heartbeatMillis = Math.min(configuredBeat, Math.max(100, leaseMillis / 2));
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "mock-idempotency-lease");
            thread.setDaemon(true);
            return thread;
        };
        this.scheduler = Executors.newSingleThreadScheduledExecutor(factory);
    }

    /** Normalize an optional key. A blank header is the unchanged, non-idempotent path. */
    public String normalizeKey(String raw) {
        if (raw == null) {
            return null;
        }
        String cleaned = raw.trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        if (cleaned.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException(
                    "Idempotency-Key must be at most " + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < cleaned.length(); i++) {
            if (cleaned.charAt(i) < 32) {
                throw new InvalidIdempotencyKeyException(
                        "Idempotency-Key must not contain control characters");
            }
        }
        return cleaned;
    }

    /** Stable fingerprint of the request fields that can change the mock response. */
    public String fingerprint(String method, String path, String queryString, String contentType,
                              long declaredLength, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            update(digest, method);
            update(digest, path);
            update(digest, queryString);
            update(digest, contentType);
            update(digest, Long.toString(declaredLength));
            digest.update(body == null ? new byte[0] : body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void update(MessageDigest digest, String value) {
        if (value != null) {
            digest.update(value.getBytes(StandardCharsets.UTF_8));
        }
        digest.update((byte) 0);
    }

    /**
     * Claim, replay, wait, or report a conflict. Waits up to the configured
     * window for an in-flight owner, so a fast duplicate normally replays
     * instead of returning 409.
     */
    public AcquireResult acquire(Long projectId, String environment, String idemKey, String fingerprint) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
        while (true) {
            RequestIdempotency existing = find(projectId, environment, idemKey);
            Instant now = Instant.now();
            if (existing == null) {
                AcquireResult created = insert(projectId, environment, idemKey, fingerprint);
                if (created != null) {
                    return created;
                }
            } else if (existing.isCompleted()) {
                if (!fingerprint.equals(existing.getFingerprint())) {
                    return AcquireResult.conflict(fingerprintConflictMessage());
                }
                if (existing.getExpiresAt() != null && !existing.getExpiresAt().isAfter(now)) {
                    Instant expiresAt = now.plus(ttlHours, ChronoUnit.HOURS);
                    int recycled = repository.recycleExpired(existing.getId(), fingerprint, now,
                            expiresAt, now.plusMillis(leaseMillis), instanceId);
                    if (recycled == 1) {
                        RequestIdempotency fresh = find(projectId, environment, idemKey);
                        if (fresh != null) {
                            return AcquireResult.owned(toClaim(fresh));
                        }
                    }
                } else {
                    return AcquireResult.replay(toStored(existing), existing.getAttempt());
                }
            } else {
                if (!fingerprint.equals(existing.getFingerprint())) {
                    return AcquireResult.conflict(fingerprintConflictMessage());
                }
                boolean stale = existing.getLeaseExpiresAt() == null
                        || !existing.getLeaseExpiresAt().isAfter(now);
                if (stale) {
                    Instant expiresAt = now.plus(ttlHours, ChronoUnit.HOURS);
                    int taken = repository.takeover(existing.getId(), fingerprint, now,
                            expiresAt, now.plusMillis(leaseMillis), instanceId);
                    if (taken == 1) {
                        RequestIdempotency fresh = find(projectId, environment, idemKey);
                        if (fresh != null) {
                            log.warn("idempotency takeover: claim={} project={} env={} attempt={}",
                                    fresh.getId(), projectId, environment, fresh.getAttempt());
                            return AcquireResult.owned(toClaim(fresh));
                        }
                    }
                }
            }

            if (System.nanoTime() >= deadline) {
                return AcquireResult.inProgress();
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return AcquireResult.inProgress();
            }
        }
    }

    private AcquireResult insert(Long projectId, String environment, String idemKey, String fingerprint) {
        Instant now = Instant.now();
        RequestIdempotency claim = new RequestIdempotency();
        claim.setProjectId(projectId);
        claim.setEnvironment(environment == null ? "" : environment);
        claim.setIdemKey(idemKey);
        claim.setFingerprint(fingerprint);
        claim.setCreatedAt(now);
        claim.setExpiresAt(now.plus(ttlHours, ChronoUnit.HOURS));
        claim.setLeaseExpiresAt(now.plusMillis(leaseMillis));
        claim.setHeartbeatAt(now);
        claim.setAttempt(1);
        claim.setInstanceId(instanceId);
        try {
            RequestIdempotency saved = transaction.execute(status -> repository.saveAndFlush(claim));
            return saved == null ? null : AcquireResult.owned(toClaim(saved));
        } catch (DataIntegrityViolationException e) {
            // Another instance won the unique constraint; the loop reads its row.
            return null;
        }
    }

    private RequestIdempotency find(Long projectId, String environment, String idemKey) {
        return repository.findByProjectIdAndEnvironmentAndIdemKey(
                projectId, environment == null ? "" : environment, idemKey).orElse(null);
    }

    private Claim toClaim(RequestIdempotency entity) {
        return new Claim(entity.getId(), entity.getAttempt(), entity.getFingerprint(),
                entity.getProjectId(), entity.getEnvironment(), entity.getIdemKey());
    }

    private StoredResponse toStored(RequestIdempotency entity) {
        return new StoredResponse(entity.getResponseStatus(),
                jsonSupport.readStringListMap(entity.getResponseHeaders()),
                entity.getResponseBody());
    }

    /** Start lease renewal before a potentially slow rule delay runs. */
    public Lease startLease(Claim claim) {
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
            try {
                if (repository.heartbeat(claim.id(), claim.attempt(), Instant.now(),
                        Instant.now().plusMillis(leaseMillis)) == 0) {
                    throw new IllegalStateException("claim is no longer owned");
                }
            } catch (RuntimeException e) {
                // Stop quietly: completion's attempt guard and takeover rules
                // already protect the row. A transient DB hiccup must not kill
                // the request thread.
                log.warn("idempotency lease renewal failed: claim={} attempt={}: {}",
                        claim.id(), claim.attempt(), e.getMessage());
            }
        }, heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
        return new Lease(future);
    }

    /**
     * Store the exact response so a duplicate can replay it. Returns false when
     * the lease was taken over first; the old worker's response must not win.
     */
    public boolean complete(Claim claim, ResponseEntity<byte[]> response) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        HttpHeaders source = response.getHeaders();
        for (Map.Entry<String, List<String>> entry : source.entrySet()) {
            headers.put(entry.getKey(), new ArrayList<>(entry.getValue()));
        }
        String body = response.getBody() == null
                ? null : new String(response.getBody(), StandardCharsets.UTF_8);
        int updated = repository.complete(claim.id(), claim.attempt(), response.getStatusCode().value(),
                jsonSupport.write(headers), body, Instant.now(), instanceId);
        if (updated == 0) {
            log.warn("idempotency completion skipped: claim={} attempt={} was taken over",
                    claim.id(), claim.attempt());
        }
        return updated == 1;
    }

    /** Expire an unfulfilled claim after an unexpected failure so retry can proceed. */
    public void release(Claim claim) {
        try {
            Instant now = Instant.now();
            repository.release(claim.id(), claim.attempt(), now, now.minusMillis(1000));
        } catch (RuntimeException e) {
            log.warn("idempotency release failed: claim={}: {}", claim.id(), e.getMessage());
        }
    }

    /**
     * Read-only operator view. Returns no idem_key or fingerprint, matching
     * check's claim query; instanceId narrows to the last owner/completer.
     */
    public List<ClaimView> claims(String instanceId, int limit) {
        int bounded = Math.max(1, Math.min(limit, 200));
        Pageable pageable = PageRequest.of(0, bounded, Sort.by(Sort.Direction.DESC, "id"));
        String normalized = instanceId == null || instanceId.isBlank()
                ? null : instanceId.trim();
        Page<RequestIdempotency> page = normalized == null
                ? repository.findAllByOrderByIdDesc(pageable)
                : repository.findByInstanceIdOrderByIdDesc(normalized, pageable);
        return page.getContent().stream().map(ClaimView::from).toList();
    }

    @PreDestroy
    void shutdown() {
        scheduler.shutdownNow();
    }

    public record ClaimView(Long id, Long projectId, String environment, int attempt,
                            String instanceId, Instant createdAt, Instant expiresAt,
                            Instant leaseExpiresAt, Instant heartbeatAt, Instant completedAt,
                            Integer responseStatus) {
        static ClaimView from(RequestIdempotency row) {
            return new ClaimView(row.getId(), row.getProjectId(), row.getEnvironment(),
                    row.getAttempt(), row.getInstanceId(), row.getCreatedAt(), row.getExpiresAt(),
                    row.getLeaseExpiresAt(), row.getHeartbeatAt(), row.getCompletedAt(),
                    row.getResponseStatus());
        }
    }

    public enum Status {
        OWNED, REPLAY, CONFLICT, IN_PROGRESS
    }

    public record Claim(long id, int attempt, String fingerprint,
                        Long projectId, String environment, String idemKey) {
    }

    public record StoredResponse(int status, Map<String, List<String>> headers, String body) {
    }

    public record AcquireResult(Status status, Claim claim, StoredResponse response,
                                int attempt, String message) {

        static AcquireResult owned(Claim claim) {
            return new AcquireResult(Status.OWNED, claim, null, claim.attempt(), null);
        }

        static AcquireResult replay(StoredResponse response, int attempt) {
            return new AcquireResult(Status.REPLAY, null, response, attempt, null);
        }

        static AcquireResult conflict(String message) {
            return new AcquireResult(Status.CONFLICT, null, null, 0, message);
        }

        static AcquireResult inProgress() {
            return new AcquireResult(Status.IN_PROGRESS, null, null, 0,
                    "an identical request is still running; retry with the same key");
        }
    }

    public static final class Lease implements AutoCloseable {
        private final ScheduledFuture<?> future;

        private Lease(ScheduledFuture<?> future) {
            this.future = future;
        }

        @Override
        public void close() {
            future.cancel(false);
        }
    }

    public static class InvalidIdempotencyKeyException extends RuntimeException {
        public InvalidIdempotencyKeyException(String message) {
            super(message);
        }
    }

    private String fingerprintConflictMessage() {
        return "Idempotency-Key was reused with a different request fingerprint";
    }
}
