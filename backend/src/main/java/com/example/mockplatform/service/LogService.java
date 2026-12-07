package com.example.mockplatform.service;

import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.repository.InvocationLogRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class LogService {

    private static final int SUMMARY_LIMIT = 4000;

    private final InvocationLogRepository logRepository;
    private final ProjectService projectService;

    public LogService(InvocationLogRepository logRepository, ProjectService projectService) {
        this.logRepository = logRepository;
        this.projectService = projectService;
    }

    @Transactional(readOnly = true)
    public Page<InvocationLog> query(Long projectId, String type, int page, int size) {
        projectService.get(projectId);
        Pageable pageable = PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                Sort.by(Sort.Direction.DESC, "id"));
        if (type == null || type.isBlank()) {
            return logRepository.findByProjectId(projectId, pageable);
        }
        return logRepository.findByProjectIdAndType(projectId, type.trim().toUpperCase(), pageable);
    }

    @Transactional
    public void record(Long projectId, String type, String target, boolean matched,
                       String requestSummary, String responseSummary, long durationMs) {
        InvocationLog log = new InvocationLog();
        log.setProjectId(projectId);
        log.setType(type);
        log.setTarget(truncate(target, 512));
        log.setMatched(matched);
        log.setRequestSummary(truncate(requestSummary, SUMMARY_LIMIT));
        log.setResponseSummary(truncate(responseSummary, SUMMARY_LIMIT));
        log.setDurationMs(Math.max(0, durationMs));
        logRepository.save(log);
    }

    private String truncate(String value, int limit) {
        if (value == null) {
            return null;
        }
        return value.length() <= limit ? value : value.substring(0, limit) + "...[truncated]";
    }
}
