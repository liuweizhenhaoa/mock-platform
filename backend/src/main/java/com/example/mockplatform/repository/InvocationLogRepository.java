package com.example.mockplatform.repository;

import com.example.mockplatform.entity.InvocationLog;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

public interface InvocationLogRepository extends JpaRepository<InvocationLog, Long> {

    @Query("select l from InvocationLog l where l.projectId = :projectId "
            + "and (:type is null or l.type = :type) "
            + "and (:matched is null or l.matched = :matched) "
            + "and (:faultPattern is null or l.responseSummary like :faultPattern) "
            + "and (:environment is null or l.environment = :environment) "
            + "and (:instanceId is null or l.instanceId = :instanceId) "
            + "and (:traceId is null or l.traceId = :traceId or l.clientTraceId = :traceId) "
            + "and (:tradeBatch is null or l.tradeBatch = :tradeBatch) "
            + "and (:headerNeedle is null or locate(:headerNeedle, lower(l.requestHeaders)) > 0) "
            + "and (:ruleId is null or l.ruleId = :ruleId) "
            + "and (:pathPattern is null or lower(l.requestPath) like :pathPattern "
            + "     or lower(l.target) like :pathPattern)")
    Page<InvocationLog> search(@Param("projectId") Long projectId,
                               @Param("type") String type,
                               @Param("matched") Boolean matched,
                               @Param("faultPattern") String faultPattern,
                               @Param("environment") String environment,
                               @Param("instanceId") String instanceId,
                               @Param("traceId") String traceId,
                               @Param("tradeBatch") String tradeBatch,
                               @Param("headerNeedle") String headerNeedle,
                               @Param("ruleId") Long ruleId,
                               @Param("pathPattern") String pathPattern,
                               Pageable pageable);

    @Query("select l from InvocationLog l where l.projectId = :projectId "
            + "and (:type is null or l.type = :type) "
            + "and (:matched is null or l.matched = :matched) "
            + "and (:faultPattern is null or l.responseSummary like :faultPattern) "
            + "and l.environment in :environments "
            + "and (:instanceId is null or l.instanceId = :instanceId) "
            + "and (:traceId is null or l.traceId = :traceId or l.clientTraceId = :traceId) "
            + "and (:tradeBatch is null or l.tradeBatch = :tradeBatch) "
            + "and (:headerNeedle is null or locate(:headerNeedle, lower(l.requestHeaders)) > 0) "
            + "and (:ruleId is null or l.ruleId = :ruleId) "
            + "and (:pathPattern is null or lower(l.requestPath) like :pathPattern "
            + "     or lower(l.target) like :pathPattern)")
    Page<InvocationLog> searchScoped(@Param("projectId") Long projectId,
                                     @Param("type") String type,
                                     @Param("matched") Boolean matched,
                                     @Param("faultPattern") String faultPattern,
                                     @Param("environments") List<String> environments,
                                     @Param("instanceId") String instanceId,
                                     @Param("traceId") String traceId,
                                     @Param("tradeBatch") String tradeBatch,
                                     @Param("headerNeedle") String headerNeedle,
                                     @Param("ruleId") Long ruleId,
                                     @Param("pathPattern") String pathPattern,
                                     Pageable pageable);
    /** R28：按平台追踪号或调用方 X-Trace-Id 取该项目最新的若干条日志，用于请求级追踪解释。 */
    @Query("select l from InvocationLog l where l.projectId = :projectId "
            + "and (l.traceId = :traceId or l.clientTraceId = :traceId) order by l.id desc")
    List<InvocationLog> findByTrace(@Param("projectId") Long projectId,
                                    @Param("traceId") String traceId,
                                    Pageable pageable);

    Page<InvocationLog> findByProjectId(Long projectId, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndType(Long projectId, String type, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndMatched(Long projectId, boolean matched, Pageable pageable);

    Page<InvocationLog> findByProjectIdAndTypeAndMatched(Long projectId, String type, boolean matched,
                                                         Pageable pageable);

    void deleteByProjectId(Long projectId);

    /**
     * Ids of logs strictly older than {@code cutoff}, ordered for stable batching. Retention uses
     * this instead of a database-specific {@code DELETE ... LIMIT} so H2/PostgreSQL/SQLite can all
     * execute the same JPQL.
     */
    @Query("select l.id from InvocationLog l where l.createdAt < :cutoff order by l.id")
    List<Long> findIdsCreatedBefore(@Param("cutoff") Instant cutoff, Pageable pageable);

    /**
     * Deletes exactly one batch. Each call commits in its own transaction, so a large backlog is
     * never held in one long transaction and a repeated cleanup simply deletes the next batch.
     */
    @Modifying
    @Transactional
    @Query("delete from InvocationLog l where l.id in :ids")
    int deleteAllByIdIn(@Param("ids") List<Long> ids);

    long countByProjectId(Long projectId);

    /** 自监控（R36）：最近窗口内的调用日志条数与未命中条数。 */
    long countByCreatedAtAfter(Instant since);

    long countByCreatedAtAfterAndMatchedFalse(Instant since);

    long countByProjectIdAndMatchedTrue(Long projectId);

    long countByProjectIdAndEnvironment(Long projectId, String environment);

    long countByProjectIdAndEnvironmentAndMatchedTrue(Long projectId, String environment);

    @Query("select count(l.id) from InvocationLog l where l.projectId = :projectId and l.type = 'HTTP' "
            + "and l.matched = true and l.ruleId = :ruleId and l.environment = :environment "
            + "and l.createdAt >= :since")
    long countHitsForRule(@Param("projectId") Long projectId,
                          @Param("ruleId") Long ruleId,
                          @Param("environment") String environment,
                          @Param("since") Instant since);

    @Query("select l from InvocationLog l where l.projectId = :projectId and l.type = 'HTTP' "
            + "and l.matched = true and l.ruleId = :ruleId and l.environment = :environment "
            + "order by l.id desc")
    List<InvocationLog> recentHitsForRule(@Param("projectId") Long projectId,
                                          @Param("ruleId") Long ruleId,
                                          @Param("environment") String environment,
                                          Pageable pageable);

    @Query("select l.ruleId, max(l.createdAt) from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.environment = :environment "
            + "and l.ruleId is not null group by l.ruleId")
    List<Object[]> lastHitByRule(@Param("projectId") Long projectId,
                                 @Param("type") String type,
                                 @Param("environment") String environment);

    /**
     * Per-rule hit counts inside a window, for the Case workbench's 「近 24h 命中」. The fourth column
     * is {@code max(l.id)}: ids are identity-generated, so it points at that rule's newest row and the
     * evidence can be loaded in one batch instead of a database-specific "latest per group" query.
     */
    @Query("select l.ruleId, count(l.id), max(l.createdAt), max(l.id) from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = true "
            + "and l.ruleId is not null and l.environment = :environment and l.createdAt >= :since "
            + "group by l.ruleId")
    List<Object[]> hitCountsByRule(@Param("projectId") Long projectId,
                                   @Param("type") String type,
                                   @Param("environment") String environment,
                                   @Param("since") Instant since);

    /**
     * Unmatched requests grouped by the concrete method+path and the machine reason, so an interface
     * can say "近 24h 2 次没命中（NO_RULE）" instead of hiding the 404s behind the rule list.
     */
    @Query("select l.httpMethod, l.requestPath, l.missReason, count(l.id), max(l.createdAt), max(l.id) "
            + "from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = false "
            + "and l.environment = :environment and l.createdAt >= :since "
            + "group by l.httpMethod, l.requestPath, l.missReason")
    List<Object[]> missCountsByPath(@Param("projectId") Long projectId,
                                    @Param("type") String type,
                                    @Param("environment") String environment,
                                    @Param("since") Instant since);

    /**
     * Per-rule counts of fault-injected answers (response summary starts with the platform's
     * {@code 000 mock 故障注入} marker) inside a window, same grouping contract as
     * {@link #hitCountsByRule}: faults are still hits, this just says how many of them were injected.
     */
    @Query("select l.ruleId, count(l.id) from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = true "
            + "and l.ruleId is not null and l.environment = :environment and l.createdAt >= :since "
            + "and l.responseSummary like :faultPattern "
            + "group by l.ruleId")
    List<Object[]> faultCountsByRule(@Param("projectId") Long projectId,
                                     @Param("type") String type,
                                     @Param("environment") String environment,
                                     @Param("since") Instant since,
                                     @Param("faultPattern") String faultPattern);

    /**
     * Hit rows folded into (UTC year, month, day, hour, minute, ruleId) buckets. The trend chart needs
     * one scan instead of one query per bucket, and {@code extract} keeps the statement portable
     * (Hibernate translates it per dialect) the way the retention queries do. The id list is required
     * and computed by the service (rules with hits in the window, or the drilled subset), so no null
     * {@code in} predicate ever reaches the database.
     */
    @Query("select extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt), l.ruleId, count(l.id) "
            + "from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = true "
            + "and l.ruleId is not null and l.environment = :environment and l.createdAt >= :since "
            + "and l.ruleId in :ruleIds "
            + "group by extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt), l.ruleId")
    List<Object[]> hitBucketsByMinute(@Param("projectId") Long projectId,
                                      @Param("type") String type,
                                      @Param("environment") String environment,
                                      @Param("since") Instant since,
                                      @Param("ruleIds") List<Long> ruleIds);

    /** Same buckets as {@link #hitBucketsByMinute}, limited to fault-injected answers. */
    @Query("select extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt), l.ruleId, count(l.id) "
            + "from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = true "
            + "and l.ruleId is not null and l.environment = :environment and l.createdAt >= :since "
            + "and l.ruleId in :ruleIds and l.responseSummary like :faultPattern "
            + "group by extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt), l.ruleId")
    List<Object[]> faultBucketsByMinute(@Param("projectId") Long projectId,
                                        @Param("type") String type,
                                        @Param("environment") String environment,
                                        @Param("since") Instant since,
                                        @Param("ruleIds") List<Long> ruleIds,
                                        @Param("faultPattern") String faultPattern);

    /**
     * Miss rows folded into (UTC year, month, day, hour, minute) buckets for the listed concrete paths.
     * Paths are exact request URLs (a miss carries no rule), so the service passes the URLs it already
     * grouped in {@link #missCountsByPath}; rows without a stored path stay outside the trend, matching
     * the workbench, which can only link what it can name.
     */
    @Query("select extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt), count(l.id) "
            + "from InvocationLog l "
            + "where l.projectId = :projectId and l.type = :type and l.matched = false "
            + "and l.environment = :environment and l.createdAt >= :since "
            + "and l.requestPath in :paths "
            + "group by extract(year from l.createdAt), extract(month from l.createdAt), extract(day from l.createdAt), "
            + "extract(hour from l.createdAt), extract(minute from l.createdAt)")
    List<Object[]> missBucketsByMinute(@Param("projectId") Long projectId,
                                       @Param("type") String type,
                                       @Param("environment") String environment,
                                       @Param("since") Instant since,
                                       @Param("paths") List<String> paths);

    /**
     * The columns the evidence panel needs, without the request/response bodies and the candidate-rule
     * diagnostics that make a full entity read expensive on a busy project.
     */
    @Query("select l.id, l.traceId, l.ruleId, l.ruleName, l.httpMethod, l.requestPath, l.requestQuery, "
            + "l.requestHeaders, l.responseSummary, l.durationMs, l.createdAt, l.missReason "
            + "from InvocationLog l where l.id in :ids")
    List<Object[]> evidenceByIds(@Param("ids") List<Long> ids);
}
