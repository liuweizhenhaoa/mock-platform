package com.example.mockplatform.service;

import com.example.mockplatform.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class StatsService {

    private final ProjectService projectService;
    private final HttpMockRuleRepository httpMockRuleRepository;
    private final MethodMockRuleRepository methodMockRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final CacheEntryRepository cacheEntryRepository;
    private final InvocationLogRepository invocationLogRepository;

    public StatsService(ProjectService projectService,
                        HttpMockRuleRepository httpMockRuleRepository,
                        MethodMockRuleRepository methodMockRuleRepository,
                        MqTopicRepository mqTopicRepository,
                        CacheEntryRepository cacheEntryRepository,
                        InvocationLogRepository invocationLogRepository) {
        this.projectService = projectService;
        this.httpMockRuleRepository = httpMockRuleRepository;
        this.methodMockRuleRepository = methodMockRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.cacheEntryRepository = cacheEntryRepository;
        this.invocationLogRepository = invocationLogRepository;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> stats(Long projectId) {
        projectService.get(projectId);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("httpRules", httpMockRuleRepository.countByProjectId(projectId));
        stats.put("methodRules", methodMockRuleRepository.countByProjectId(projectId));
        stats.put("mqTopics", mqTopicRepository.countByProjectId(projectId));
        stats.put("cacheEntries", cacheEntryRepository.countByProjectId(projectId));
        stats.put("logs", invocationLogRepository.countByProjectId(projectId));
        stats.put("matchedLogs", invocationLogRepository.countByProjectIdAndMatchedTrue(projectId));
        return stats;
    }
}
