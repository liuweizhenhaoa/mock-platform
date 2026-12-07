package com.example.mockplatform.service;

import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.repository.InvocationLogRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
    private static final String DEFAULT_MISS_REASON = "UNKNOWN";

    private final InvocationLogRepository logRepository;
    private final ProjectService projectService;
    private final TransactionTemplate logTransaction;

    public LogService(InvocationLogRepository logRepository,
                      ProjectService projectService,
                      PlatformTransactionManager transactionManager) {
        this.logRepository = logRepository;
        this.projectService = projectService;
        this.logTransaction = new TransactionTemplate(transactionManager);
        this.logTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, Boolean matched,
                                     String environment, int page, int size) {
        projectService.get(projectId);
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        String normalizedType = type == null || type.isBlank() ? null : type.trim().toUpperCase();
        String normalizedEnvironment = environment == null || environment.isBlank()
                ? null : environment.trim();
        return logRepository.search(projectId, normalizedType, matched, normalizedEnvironment, pageable);
    }

    /**
     * @param projectId      null only when an HTTP call referenced an unknown project code
     * @param matched        true only when a mock result was actually returned to the caller
     * @param missReason     machine readable reason, forced to a non-empty value when matched=false
     */
    public void record(Long projectId, String type, String target, boolean matched,
                       Long ruleId, String ruleName, String missReason,
                       String requestSummary, String requestHeaders, String requestBody,
                       String responseSummary, long durationMs) {
        record(projectId, null, type, target, matched, ruleId, ruleName, missReason,
                requestSummary, requestHeaders, requestBody, responseSummary, durationMs);
    }

    public void record(Long projectId, String environment, String type, String target, boolean matched,
                       Long ruleId, String ruleName, String missReason,
                       String requestSummary, String requestHeaders, String requestBody,
                       String responseSummary, long durationMs) {
        InvocationLog entry = new InvocationLog();
        entry.setProjectId(projectId);
        entry.setEnvironment(LogSanitizer.truncate(environment, 64));
        entry.setType(type);
        entry.setTarget(LogSanitizer.truncate(target, 512));
        entry.setMatched(matched);
        entry.setRuleId(ruleId);
        entry.setRuleName(LogSanitizer.truncate(ruleName, 255));
        entry.setMissReason(matched ? null
                : LogSanitizer.truncate(missReason == null || missReason.isBlank() ? DEFAULT_MISS_REASON : missReason, 64));
        entry.setRequestSummary(LogSanitizer.truncate(requestSummary, SUMMARY_LIMIT));
        entry.setRequestHeaders(LogSanitizer.truncate(requestHeaders, LogSanitizer.HEADER_BYTE_LIMIT));
        entry.setRequestBody(LogSanitizer.truncate(requestBody, LogSanitizer.BODY_BYTE_LIMIT));
        entry.setResponseSummary(LogSanitizer.truncate(responseSummary, SUMMARY_LIMIT));
        entry.setDurationMs(Math.max(0, durationMs));
        try {
            logTransaction.executeWithoutResult(status -> logRepository.save(entry));
        } catch (RuntimeException e) {
            log.warn("Unable to persist {} invocation log for project {}: {}", type, projectId, e.getMessage());
        }
    }
}
