package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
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

    /**
     * Counts for the whole project, or for one environment when {@code environmentCode} is set.
     * MQ topics stay project-level (topics are containers); cache keys are environment-scoped.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> stats(Long projectId, String environmentCode) {        projectService.get(projectId);
        Long environmentId = null;
        String normalizedCode = null;
        if (environmentCode != null && !environmentCode.isBlank()) {
            var environment = projectService.resolveEnvironment(projectId, environmentCode);
            environmentId = environment.getId();
            normalizedCode = environment.getCode();
        }
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("environment", normalizedCode);
        stats.put("httpRules", environmentId == null
                ? httpMockRuleRepository.countByProjectId(projectId)
                : httpMockRuleRepository.countByProjectIdAndEnvironmentId(projectId, environmentId));
        stats.put("methodRules", environmentId == null
                ? methodMockRuleRepository.countByProjectId(projectId)
                : methodMockRuleRepository.countByProjectIdAndEnvironmentId(projectId, environmentId));
        // MQ topics are project-level containers; cache keys follow the environment.
        stats.put("mqTopics", mqTopicRepository.countByProjectId(projectId));
        stats.put("cacheEntries", environmentId == null
                ? cacheEntryRepository.countByProjectId(projectId)
                : cacheEntryRepository.countByProjectIdAndEnvironmentId(projectId, environmentId));
        stats.put("logs", normalizedCode == null
                ? invocationLogRepository.countByProjectId(projectId)
                : invocationLogRepository.countByProjectIdAndEnvironment(projectId, normalizedCode));
        stats.put("matchedLogs", normalizedCode == null
                ? invocationLogRepository.countByProjectIdAndMatchedTrue(projectId)
                : invocationLogRepository.countByProjectIdAndEnvironmentAndMatchedTrue(projectId, normalizedCode));
        return stats;
    }

    /**
     * Counts restricted to the environments the current user can see. Used for members who do not
     * have MANAGE on the project; totals are summed per visible environment instead of trusting a
     * project-wide count that would include other users' personal environments.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> statsScoped(Long projectId, List<Environment> environments) {
        projectService.get(projectId);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("environment", null);
        long httpRules = 0;
        long methodRules = 0;
        long cacheEntries = 0;
        long logs = 0;
        long matchedLogs = 0;
        for (var environment : environments) {
            Long environmentId = environment.getId();
            String code = environment.getCode();
            httpRules += httpMockRuleRepository.countByProjectIdAndEnvironmentId(projectId, environmentId);
            methodRules += methodMockRuleRepository.countByProjectIdAndEnvironmentId(projectId, environmentId);
            cacheEntries += cacheEntryRepository.countByProjectIdAndEnvironmentId(projectId, environmentId);
            logs += invocationLogRepository.countByProjectIdAndEnvironment(projectId, code);
            matchedLogs += invocationLogRepository.countByProjectIdAndEnvironmentAndMatchedTrue(projectId, code);
        }
        // Topics are project-level containers and stay visible to every project member.
        stats.put("httpRules", httpRules);
        stats.put("methodRules", methodRules);
        stats.put("mqTopics", mqTopicRepository.countByProjectId(projectId));
        stats.put("cacheEntries", cacheEntries);
        stats.put("logs", logs);
        stats.put("matchedLogs", matchedLogs);
        return stats;
    }
}
