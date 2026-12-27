package com.example.mockplatform.service;

import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Locale;

/**
 * Writes and reads invocation logs.
 *
 * <p>Log writes run in their own transaction and swallow failures: observability must never turn a
 * successful mock response into an HTTP 500.</p>
 */
@Slf4j
@Service
public class LogService {

    private static final int SUMMARY_LIMIT = 4000;
    private static final int DIAGNOSTICS_LIMIT = 60000;
    private static final String DEFAULT_MISS_REASON = "UNKNOWN";
    public static final int EXPORT_LIMIT = 10_000;

    private final InvocationLogRepository logRepository;
    private final ProjectService projectService;
    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqRuleRepository mqRuleRepository;
    private final TransactionTemplate logTransaction;
    private final ThreadLocal<List<InvocationLog>> deferredLogs = new ThreadLocal<>();
    private final String instanceId;

    public LogService(InvocationLogRepository logRepository,
                      ProjectService projectService,
                      HttpMockRuleRepository httpRuleRepository,
                      MethodMockRuleRepository methodRuleRepository,
                      MqRuleRepository mqRuleRepository,
                      PlatformTransactionManager transactionManager,
                      Environment environment) {
        this.logRepository = logRepository;
        this.projectService = projectService;
        this.httpRuleRepository = httpRuleRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.logTransaction = new TransactionTemplate(transactionManager);
        // SQLite has one writer at a time. REQUIRES_NEW inside an outer write transaction (MQ
        // publish/consume, cache writes) would wait for that outer transaction to commit and then
        // fail with SQLITE_BUSY. Join the caller transaction there; other databases keep the
        // independent transaction so a failed log can never break a successful mock response.
        String datasourceUrl = environment.getProperty("spring.datasource.url", "");
        String driverClass = environment.getProperty("spring.datasource.driver-class-name", "");
        boolean sqlite = datasourceUrl.startsWith("jdbc:sqlite:")
                || driverClass.toLowerCase().contains("sqlite");
        this.logTransaction.setPropagationBehavior(sqlite
                ? TransactionDefinition.PROPAGATION_REQUIRED
                : TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.instanceId = resolveInstanceId(environment);
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String traceId, int page, int size) {
        return query(projectId, type, matched, environment, null, traceId, page, size);
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String instanceId, String traceId,
                                     int page, int size) {
        return query(projectId, type, matched, environment, instanceId, traceId, null, null, page, size);
    }

    /** Same query with the optional rule/path filters used by the log page and rule drill-down. */
    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String instanceId, String traceId,
                                     Long ruleId, String path, int page, int size) {
        return query(projectId, type, matched, environment, instanceId, traceId, ruleId, path, null,
                page, size);
    }

    /** Same query plus the X-Trade-Batch filter (null keeps older callers unchanged). */
    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String instanceId, String traceId,
                                     Long ruleId, String path, String tradeBatch,
                                     int page, int size) {
        return query(projectId, type, matched, environment, instanceId, traceId, ruleId, path,
                tradeBatch, null, null, page, size);
    }

    /** Same query with an optional generic request-header filter (name and/or value). */
    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String instanceId, String traceId,
                                     Long ruleId, String path, String tradeBatch,
                                     String headerName, String headerValue,
                                     int page, int size) {
        return query(projectId, type, matched, environment, instanceId, traceId, ruleId, path,
                tradeBatch, headerName, headerValue, null, page, size);
    }

    /** Same query with the additive 「只看故障注入」 flag (matched rows carrying the fault summary marker). */
    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, String instanceId, String traceId,
                                     Long ruleId, String path, String tradeBatch,
                                     String headerName, String headerValue, Boolean fault,
                                     int page, int size) {
        projectService.get(projectId);
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        String normalizedType = type == null || type.isBlank() ? null : type.trim().toUpperCase();
        String normalizedEnvironment = environment == null || environment.isBlank()
                ? null : environment.trim();
        String normalizedInstance = normalizeInstanceId(instanceId);
        String normalizedTrace = traceId == null || traceId.isBlank() ? null : traceId.trim();
        String normalizedBatch = normalizeTradeBatch(tradeBatch);
        String headerNeedle = normalizeHeaderNeedle(headerName, headerValue);
        Page<InvocationLog> result = logRepository.search(projectId, normalizedType, matched,
                normalizeFaultPattern(fault), normalizedEnvironment, normalizedInstance,
                normalizedTrace, normalizedBatch,
                headerNeedle, ruleId, normalizePathPattern(path), pageable);
        result.getContent().forEach(this::enrichOwner);
        return result;
    }

    /**
     * Project-wide log query restricted to a set of visible environment codes. Used for project
     * members without MANAGE so another user's personal environment logs never appear.
     */
    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String traceId,
                                           int page, int size) {
        return queryScoped(projectId, type, matched, environments, null, traceId, page, size);
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String instanceId,
                                           String traceId, int page, int size) {
        return queryScoped(projectId, type, matched, environments, instanceId, traceId, null, null,
                page, size);
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String instanceId,
                                           String traceId, Long ruleId, String path,
                                           int page, int size) {
        return queryScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, null, page, size);
    }

    /** Scoped variant with the additive X-Trade-Batch filter. */
    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String instanceId,
                                           String traceId, Long ruleId, String path,
                                           String tradeBatch, int page, int size) {
        return queryScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, tradeBatch, null, null, page, size);
    }

    /** Scoped variant with an optional generic request-header filter. */
    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String instanceId,
                                           String traceId, Long ruleId, String path,
                                           String tradeBatch, String headerName, String headerValue,
                                           int page, int size) {
        return queryScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, tradeBatch, headerName, headerValue, null, page, size);
    }

    /** Scoped variant with the additive 「只看故障注入」 flag. */
    @Transactional(readOnly = true)
    public Page<InvocationLog> queryScoped(Long projectId, String type, Boolean matched,
                                           List<String> environments, String instanceId,
                                           String traceId, Long ruleId, String path,
                                           String tradeBatch, String headerName, String headerValue,
                                           Boolean fault, int page, int size) {
        projectService.get(projectId);
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        if (environments == null || environments.isEmpty()) {
            return Page.empty(pageable);
        }
        String normalizedType = type == null || type.isBlank() ? null : type.trim().toUpperCase();
        String normalizedInstance = normalizeInstanceId(instanceId);
        String normalizedTrace = traceId == null || traceId.isBlank() ? null : traceId.trim();
        String normalizedBatch = normalizeTradeBatch(tradeBatch);
        String headerNeedle = normalizeHeaderNeedle(headerName, headerValue);
        Page<InvocationLog> result = logRepository.searchScoped(projectId, normalizedType, matched,
                normalizeFaultPattern(fault), environments, normalizedInstance, normalizedTrace,
                normalizedBatch, headerNeedle,
                ruleId, normalizePathPattern(path), pageable);
        result.getContent().forEach(this::enrichOwner);
        return result;
    }

    /**
     * Loads at most {@link #EXPORT_LIMIT} rows for CSV export. The extra probe row lets the caller
     * tell the user that the file was truncated instead of silently dropping older entries.
     */
    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String traceId) {
        return export(projectId, type, matched, environment, null, traceId);
    }

    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String instanceId, String traceId) {
        return export(projectId, type, matched, environment, instanceId, traceId, null, null);
    }

    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String instanceId, String traceId,
                            Long ruleId, String path) {
        return export(projectId, type, matched, environment, instanceId, traceId, ruleId, path, null);
    }

    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String instanceId, String traceId,
                            Long ruleId, String path, String tradeBatch) {
        return export(projectId, type, matched, environment, instanceId, traceId, ruleId, path,
                tradeBatch, null, null);
    }

    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String instanceId, String traceId,
                            Long ruleId, String path, String tradeBatch,
                            String headerName, String headerValue) {
        return export(projectId, type, matched, environment, instanceId, traceId, ruleId, path,
                tradeBatch, headerName, headerValue, null);
    }

    /** Export with the additive 「只看故障注入」 flag, so the CSV matches what the filtered list shows. */
    @Transactional(readOnly = true)
    public LogExport export(Long projectId, String type, Boolean matched,
                            String environment, String instanceId, String traceId,
                            Long ruleId, String path, String tradeBatch,
                            String headerName, String headerValue, Boolean fault) {
        projectService.get(projectId);
        Pageable pageable = PageRequest.of(0, EXPORT_LIMIT + 1,
                Sort.by(Sort.Direction.DESC, "id"));
        String normalizedType = type == null || type.isBlank() ? null : type.trim().toUpperCase();
        String normalizedEnvironment = environment == null || environment.isBlank()
                ? null : environment.trim();
        String normalizedInstance = normalizeInstanceId(instanceId);
        String normalizedTrace = traceId == null || traceId.isBlank() ? null : traceId.trim();
        String normalizedBatch = normalizeTradeBatch(tradeBatch);
        String headerNeedle = normalizeHeaderNeedle(headerName, headerValue);
        return toExport(logRepository.search(projectId, normalizedType, matched,
                normalizeFaultPattern(fault), normalizedEnvironment, normalizedInstance,
                normalizedTrace, normalizedBatch,
                headerNeedle, ruleId, normalizePathPattern(path), pageable).getContent());
    }

    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String traceId) {
        return exportScoped(projectId, type, matched, environments, null, traceId);
    }

    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String instanceId, String traceId) {
        return exportScoped(projectId, type, matched, environments, instanceId, traceId, null, null);
    }

    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String instanceId, String traceId,
                                  Long ruleId, String path) {
        return exportScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, null);
    }

    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String instanceId, String traceId,
                                  Long ruleId, String path, String tradeBatch) {
        return exportScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, tradeBatch, null, null);
    }

    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String instanceId, String traceId,
                                  Long ruleId, String path, String tradeBatch,
                                  String headerName, String headerValue) {
        return exportScoped(projectId, type, matched, environments, instanceId, traceId, ruleId,
                path, tradeBatch, headerName, headerValue, null);
    }

    /** Scoped export with the additive 「只看故障注入」 flag. */
    @Transactional(readOnly = true)
    public LogExport exportScoped(Long projectId, String type, Boolean matched,
                                  List<String> environments, String instanceId, String traceId,
                                  Long ruleId, String path, String tradeBatch,
                                  String headerName, String headerValue, Boolean fault) {
        projectService.get(projectId);
        if (environments == null || environments.isEmpty()) {
            return new LogExport(List.of(), false);
        }
        Pageable pageable = PageRequest.of(0, EXPORT_LIMIT + 1,
                Sort.by(Sort.Direction.DESC, "id"));
        String normalizedType = type == null || type.isBlank() ? null : type.trim().toUpperCase();
        String normalizedInstance = normalizeInstanceId(instanceId);
        String normalizedTrace = traceId == null || traceId.isBlank() ? null : traceId.trim();
        String normalizedBatch = normalizeTradeBatch(tradeBatch);
        String headerNeedle = normalizeHeaderNeedle(headerName, headerValue);
        return toExport(logRepository.searchScoped(projectId, normalizedType, matched,
                normalizeFaultPattern(fault), environments, normalizedInstance, normalizedTrace,
                normalizedBatch, headerNeedle,
                ruleId, normalizePathPattern(path), pageable).getContent());
    }

    /**
     * Maps the 「只看故障注入」 flag to the LIKE pattern over the summary written by HttpMockService.
     * The prefix constant lives with the writer so filter, stats and trend can never disagree about
     * what counts as an injected fault.
     */
    static String normalizeFaultPattern(Boolean fault) {
        return Boolean.TRUE.equals(fault) ? HttpMockService.FAULT_SUMMARY_PREFIX + "%" : null;
    }

    private static String normalizeInstanceId(String instanceId) {
        return instanceId == null || instanceId.isBlank() ? null : instanceId.trim();
    }

    private static String normalizeTradeBatch(String tradeBatch) {
        return tradeBatch == null || tradeBatch.isBlank() ? null : tradeBatch.trim();
    }

    /**
     * Combines an optional header name and value into the needle used against the sanitized,
     * lower-cased request-header block ("Name: value" lines). Null means no header filter.
     */
    static String normalizeHeaderNeedle(String headerName, String headerValue) {
        String name = headerName == null ? "" : headerName.trim().toLowerCase();
        String value = headerValue == null ? "" : headerValue.trim().toLowerCase();
        if (name.isEmpty() && value.isEmpty()) return null;
        if (name.isEmpty()) return ": " + value;
        if (value.isEmpty()) return name + ":";
        return name + ": " + value;
    }

    /** Case-insensitive contains pattern; null keeps the filter disabled. */
    private static String normalizePathPattern(String path) {
        return path == null || path.isBlank()
                ? null
                : "%" + path.trim().toLowerCase(Locale.ROOT) + "%";
    }

    /** Shared by invocation logs and idempotency claims so both label the same process. */
    public static String resolveInstanceId(Environment environment) {
        String configured = environment.getProperty("MOCK_INSTANCE_ID", "");
        if (configured != null && !configured.isBlank()) {
            return LogSanitizer.truncate(configured.trim(), 128);
        }
        String host = System.getenv("HOSTNAME");
        if (host == null || host.isBlank()) {
            host = "localhost";
        }
        String port = environment.getProperty("server.port", "8081");
        return LogSanitizer.truncate(host.trim() + ":" + port, 128);
    }

    public String getInstanceId() {
        return instanceId;
    }

    private LogExport toExport(List<InvocationLog> rows) {
        boolean truncated = rows.size() > EXPORT_LIMIT;
        List<InvocationLog> visible = truncated ? rows.subList(0, EXPORT_LIMIT) : rows;
        visible.forEach(this::enrichOwner);
        return new LogExport(visible, truncated);
    }

    public record LogExport(List<InvocationLog> rows, boolean truncated) {
    }

    @Transactional(readOnly = true)
    public InvocationLog get(Long projectId, Long logId) {
        projectService.get(projectId);
        InvocationLog entry = logRepository.findById(logId)
                .orElseThrow(() -> new com.example.mockplatform.common.NotFoundException(
                        "Invocation log " + logId + " not found"));
        if (!projectId.equals(entry.getProjectId())) {
            throw new com.example.mockplatform.common.NotFoundException(
                    "Invocation log " + logId + " not found");
        }
        enrichOwner(entry);
        return entry;
    }

    /**
     * Resolves the owner of the matched rule at read time. Legacy rows and rules deleted after
     * the call simply keep a null owner.
     */
    private void enrichOwner(InvocationLog entry) {
        if (entry == null || entry.getRuleId() == null || entry.getProjectId() == null) {
            return;
        }
        String owner = null;
        switch (entry.getType() == null ? "" : entry.getType()) {
            case "HTTP" -> owner = httpRuleRepository.findById(entry.getRuleId())
                    .filter(rule -> entry.getProjectId().equals(rule.getProjectId()))
                    .map(rule -> rule.getCreatedBy())
                    .orElse(null);
            case "METHOD" -> owner = methodRuleRepository.findById(entry.getRuleId())
                    .filter(rule -> entry.getProjectId().equals(rule.getProjectId()))
                    .map(rule -> rule.getCreatedBy())
                    .orElse(null);
            case "MQ" -> owner = mqRuleRepository.findById(entry.getRuleId())
                    .map(rule -> rule.getCreatedBy())
                    .orElse(null);
            default -> {
            }
        }
        if (owner != null && !owner.isBlank()) {
            entry.setRuleOwner(owner);
        }
    }

    /**
     * Starts buffering invocation logs for the current thread. The caller executes outside any
     * transaction (including rule delays) and later persists the buffer together with the
     * idempotency completion by calling {@link #flushDeferredLogs()} inside one transaction.
     */
    public void deferLogs() {
        deferredLogs.set(new java.util.ArrayList<>());
    }

    /**
     * Persists buffered logs inside the caller's transaction. A write failure propagates so the
     * completion marker rolls back with its log; the buffer is removed first to never leak into a
     * reused request thread.
     */
    public void flushDeferredLogs() {
        List<InvocationLog> pending = deferredLogs.get();
        deferredLogs.remove();
        if (pending != null) {
            pending.forEach(logRepository::save);
        }
    }

    /** Drops buffered logs after an aborted execution, leaving no trace on the reused thread. */
    public void discardDeferredLogs() {
        deferredLogs.remove();
    }

    /**
     * @param projectId      null only when an HTTP call referenced an unknown project code
     * @param matched        true only when a mock result was actually returned to the caller
     * @param missReason     machine readable reason, forced to a non-empty value when matched=false
     */
    public String record(Long projectId, String type, String target, boolean matched,
                         Long ruleId, String ruleName, String missReason,
                         String requestSummary, String requestHeaders, String requestBody,
                         String responseSummary, long durationMs) {
        return record(projectId, null, type, target, matched, ruleId, ruleName, missReason,
                requestSummary, requestHeaders, requestBody, responseSummary, durationMs);
    }

    public String record(Long projectId, String environment, String type, String target, boolean matched,
                         Long ruleId, String ruleName, String missReason,
                         String requestSummary, String requestHeaders, String requestBody,
                         String responseSummary, long durationMs) {
        return recordDetailed(projectId, environment, type, target, matched, ruleId, ruleName, missReason,
                requestSummary, requestHeaders, requestBody, responseSummary, durationMs,
                null, null, null, null);
    }

    /**
     * HTTP variant that keeps the concrete request parts for replay/curl and the candidate-rule
     * diagnostics. Returns the trace id that must be echoed to the caller.
     */
    public String recordDetailed(Long projectId, String environment, String type, String target,
                                 boolean matched, Long ruleId, String ruleName, String missReason,
                                 String requestSummary, String requestHeaders, String requestBody,
                                 String responseSummary, long durationMs,
                                 String httpMethod, String requestPath, String requestQuery,
                                 String diagnostics) {
        return recordDetailed(projectId, environment, type, target, matched, ruleId, ruleName,
                missReason, requestSummary, requestHeaders, requestBody, responseSummary, durationMs,
                httpMethod, requestPath, requestQuery, diagnostics, null, null);
    }

    /**
     * HTTP hit variant that also pins the matched rule version (id + number). Non-HTTP callers
     * and legacy paths keep the version columns null.
     */
    public String recordDetailed(Long projectId, String environment, String type, String target,
                                 boolean matched, Long ruleId, String ruleName, String missReason,
                                 String requestSummary, String requestHeaders, String requestBody,
                                 String responseSummary, long durationMs,
                                 String httpMethod, String requestPath, String requestQuery,
                                 String diagnostics, Long ruleVersionId, Integer ruleVersion) {
        return recordDetailed(projectId, environment, type, target, matched, ruleId, ruleName,
                missReason, requestSummary, requestHeaders, requestBody, responseSummary, durationMs,
                httpMethod, requestPath, requestQuery, diagnostics, ruleVersionId, ruleVersion, null);
    }

    /** Same as above, plus the TCP peer address observed by the server. */
    public String recordDetailed(Long projectId, String environment, String type, String target,
                                 boolean matched, Long ruleId, String ruleName, String missReason,
                                 String requestSummary, String requestHeaders, String requestBody,
                                 String responseSummary, long durationMs,
                                 String httpMethod, String requestPath, String requestQuery,
                                 String diagnostics, Long ruleVersionId, Integer ruleVersion,
                                 String remoteIp) {
        return recordDetailed(projectId, environment, type, target, matched, ruleId, ruleName,
                missReason, requestSummary, requestHeaders, requestBody, responseSummary, durationMs,
                httpMethod, requestPath, requestQuery, diagnostics, ruleVersionId, ruleVersion,
                remoteIp, null, null);
    }

    /**
     * HTTP variant that also persists the caller-provided X-Trace-Id / X-Trade-Batch.
     * The platform trace id stays authoritative; these columns are only extra lookup keys.
     */
    public String recordDetailed(Long projectId, String environment, String type, String target,
                                 boolean matched, Long ruleId, String ruleName, String missReason,
                                 String requestSummary, String requestHeaders, String requestBody,
                                 String responseSummary, long durationMs,
                                 String httpMethod, String requestPath, String requestQuery,
                                 String diagnostics, Long ruleVersionId, Integer ruleVersion,
                                 String remoteIp, String clientTraceId, String tradeBatch) {
        InvocationLog entry = new InvocationLog();
        entry.setTraceId(TraceIds.next());
        entry.setClientTraceId(LogSanitizer.truncate(clientTraceId, 128));
        entry.setTradeBatch(LogSanitizer.truncate(tradeBatch, 128));
        entry.setProjectId(projectId);
        entry.setInstanceId(LogSanitizer.truncate(instanceId, 128));
        entry.setEnvironment(LogSanitizer.truncate(environment, 64));
        entry.setType(type);
        entry.setTarget(LogSanitizer.truncate(target, 512));
        entry.setMatched(matched);
        entry.setRuleId(ruleId);
        entry.setRuleName(LogSanitizer.truncate(ruleName, 255));
        entry.setRuleVersionId(ruleVersionId);
        entry.setRuleVersion(ruleVersion);
        entry.setRemoteIp(LogSanitizer.truncate(remoteIp, 64));
        entry.setMissReason(matched ? null
                : LogSanitizer.truncate(missReason == null || missReason.isBlank() ? DEFAULT_MISS_REASON : missReason, 64));
        entry.setHttpMethod(LogSanitizer.truncate(httpMethod, 16));
        entry.setRequestPath(LogSanitizer.truncate(requestPath, 512));
        entry.setRequestQuery(LogSanitizer.truncate(requestQuery, 2048));
        entry.setDiagnostics(LogSanitizer.truncate(diagnostics, DIAGNOSTICS_LIMIT));
        entry.setRequestSummary(LogSanitizer.truncate(requestSummary, SUMMARY_LIMIT));
        entry.setRequestHeaders(LogSanitizer.truncate(requestHeaders, LogSanitizer.HEADER_BYTE_LIMIT));
        entry.setRequestBody(LogSanitizer.truncate(requestBody, LogSanitizer.BODY_BYTE_LIMIT));
        entry.setResponseSummary(LogSanitizer.truncate(responseSummary, SUMMARY_LIMIT));
        entry.setDurationMs(Math.max(0, durationMs));
        List<InvocationLog> pending = deferredLogs.get();
        if (pending != null) {
            // Flushed by the idempotency transaction after dispatch (delay included) finishes.
            pending.add(entry);
        } else {
            try {
                logTransaction.executeWithoutResult(status -> logRepository.save(entry));
            } catch (RuntimeException e) {
                log.warn("Unable to persist {} invocation log for project {}: {}", type, projectId,
                        e.getMessage());
            }
        }
        return entry.getTraceId();
    }
}
