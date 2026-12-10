package com.example.mockplatform.repository;

import com.example.mockplatform.entity.RequestIdempotency;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface RequestIdempotencyRepository extends JpaRepository<RequestIdempotency, Long> {

    Optional<RequestIdempotency> findByProjectIdAndEnvironmentAndIdemKey(
            Long projectId, String environment, String idemKey);

    Page<RequestIdempotency> findAllByOrderByIdDesc(Pageable pageable);

    Page<RequestIdempotency> findByInstanceIdOrderByIdDesc(String instanceId, Pageable pageable);

    /** Ids of claims whose replay/TTL window has ended. Live leases always expire later. */
    @Query("select r.id from RequestIdempotency r where r.expiresAt <= :cutoff order by r.id")
    List<Long> findIdsExpiredBefore(@Param("cutoff") Instant cutoff, Pageable pageable);

    /**
     * Conditional delete re-checks expires_at so a concurrent takeover/recycle that pushed the
     * row into the future is never removed by a stale id batch.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("delete from RequestIdempotency r where r.id in :ids and r.expiresAt <= :cutoff")
    int deleteExpiredByIdIn(@Param("ids") List<Long> ids, @Param("cutoff") Instant cutoff);

    /**
     * Atomically take over an expired pending claim. The conditional WHERE is
     * re-checked by the database, so among concurrent contenders exactly one
     * wins; losers re-read the now-live row and wait for its response.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RequestIdempotency r set r.fingerprint = :fingerprint, "
            + "r.createdAt = :now, r.expiresAt = :expiresAt, "
            + "r.leaseExpiresAt = :leaseExpiresAt, r.heartbeatAt = :now, "
            + "r.attempt = r.attempt + 1, r.instanceId = :instanceId, "
            + "r.responseStatus = null, "
            + "r.responseHeaders = null, r.responseBody = null, r.completedAt = null "
            + "where r.id = :id and r.completedAt is null "
            + "and (r.leaseExpiresAt is null or r.leaseExpiresAt <= :now)")
    int takeover(@Param("id") Long id,
                 @Param("fingerprint") String fingerprint,
                 @Param("now") Instant now,
                 @Param("expiresAt") Instant expiresAt,
                 @Param("leaseExpiresAt") Instant leaseExpiresAt,
                 @Param("instanceId") String instanceId);

    /**
     * Recycle a fulfilled claim whose answer TTL lapsed. This is the analogue
     * of check's insert-conflict branch for an expired completed claim; the
     * attempt restarts at 1 because this is a new request, not a takeover.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RequestIdempotency r set r.fingerprint = :fingerprint, "
            + "r.createdAt = :now, r.expiresAt = :expiresAt, "
            + "r.leaseExpiresAt = :leaseExpiresAt, r.heartbeatAt = :now, "
            + "r.attempt = 1, r.instanceId = :instanceId, r.responseStatus = null, "
            + "r.responseHeaders = null, r.responseBody = null, r.completedAt = null "
            + "where r.id = :id and r.completedAt is not null and r.expiresAt <= :now")
    int recycleExpired(@Param("id") Long id,
                       @Param("fingerprint") String fingerprint,
                       @Param("now") Instant now,
                       @Param("expiresAt") Instant expiresAt,
                       @Param("leaseExpiresAt") Instant leaseExpiresAt,
                       @Param("instanceId") String instanceId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RequestIdempotency r set r.heartbeatAt = :now, "
            + "r.leaseExpiresAt = :leaseExpiresAt "
            + "where r.id = :id and r.attempt = :attempt and r.completedAt is null")
    int heartbeat(@Param("id") Long id,
                  @Param("attempt") int attempt,
                  @Param("now") Instant now,
                  @Param("leaseExpiresAt") Instant leaseExpiresAt);

    /**
     * Publish the response. The {@code attempt} guard means a worker that lost
     * its lease can never overwrite the response of the worker that took over.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RequestIdempotency r set r.responseStatus = :status, "
            + "r.responseHeaders = :headers, r.responseBody = :body, "
            + "r.completedAt = :now, r.heartbeatAt = :now, r.leaseExpiresAt = null, "
            + "r.instanceId = :instanceId "
            + "where r.id = :id and r.attempt = :attempt and r.completedAt is null")
    int complete(@Param("id") Long id,
                 @Param("attempt") int attempt,
                 @Param("status") int status,
                 @Param("headers") String headers,
                 @Param("body") String body,
                 @Param("now") Instant now,
                 @Param("instanceId") String instanceId);

    /**
     * Give up an unfulfilled claim immediately after an unexpected failure so
     * a retry can take over at once instead of waiting for the lease to lapse.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update RequestIdempotency r set r.heartbeatAt = :now, "
            + "r.leaseExpiresAt = :leaseExpiresAt "
            + "where r.id = :id and r.attempt = :attempt and r.completedAt is null")
    int release(@Param("id") Long id,
                @Param("attempt") int attempt,
                @Param("now") Instant now,
                @Param("leaseExpiresAt") Instant leaseExpiresAt);
}
