package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentHeartbeatRequest;
import com.example.mockplatform.dto.AgentOfflineRequest;
import com.example.mockplatform.dto.AgentRetentionInfo;
import com.example.mockplatform.dto.AgentRuleStatus;
import com.example.mockplatform.dto.AgentStatusView;
import com.example.mockplatform.entity.AgentStatus;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.AgentStatusRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

@Slf4j
@Service
public class AgentStatusService {

    private static final int DEFAULT_HEARTBEAT_SECONDS = 10;

    private final AgentStatusRepository agentStatusRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final long configuredOfflineAfterSeconds;
    private final long offlineRetentionDays;
    private final boolean cleanupEnabled;
    private final String cleanupCron;

    public AgentStatusService(AgentStatusRepository agentStatusRepository,
                              MethodMockRuleRepository methodRuleRepository,
                              ProjectService projectService,
                              JsonSupport jsonSupport,
                              @Value("${mock.agent.offline-after-seconds:0}") long configuredOfflineAfterSeconds,
                              @Value("${mock.agent.retention-days:7}") long offlineRetentionDays,
                              @Value("${mock.agent.cleanup.enabled:true}") boolean cleanupEnabled,
                              @Value("${mock.agent.cleanup.cron:0 40 3 * * *}") String cleanupCron) {
        this.agentStatusRepository = agentStatusRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.configuredOfflineAfterSeconds = configuredOfflineAfterSeconds;
        this.offlineRetentionDays = offlineRetentionDays;
        this.cleanupEnabled = cleanupEnabled;
        this.cleanupCron = cleanupCron;
    }

    /**
     * 自动清理口径（backlog #10）：与 {@code AgentStatusCleanupScheduler} 读取同一组配置，
     * retentionDays &lt;= 0 表示关闭按期删除，前端据此提示容量风险。
     */
    public AgentRetentionInfo retentionInfo() {
        return new AgentRetentionInfo(offlineRetentionDays, cleanupEnabled, cleanupCron);
    }

    @Transactional
    public void heartbeat(Project project, AgentHeartbeatRequest request) {
        heartbeat(project, request, null);
    }

    @Transactional
    public void heartbeat(Project project, AgentHeartbeatRequest request, String remoteIp) {
        Instant now = Instant.now();
        AgentStatus status = agentStatusRepository
                .findByProjectIdAndAgentId(project.getId(), request.agentId())
                .orElseGet(AgentStatus::new);
        status.setProjectId(project.getId());
        status.setAgentId(request.agentId());
        status.setInstanceId(truncate(request.instanceId(), 128));
        status.setRemoteIp(truncate(remoteIp, 64));
        // Missing environment selects the project default; an unknown code fails the heartbeat.
        String environment = projectService.resolveEnvironment(project.getId(), request.environment()).getCode();
        if (request.environment() == null || request.environment().isBlank()) {
            log.info("Agent {} did not declare an environment; using project default '{}'",
                    request.agentId(), environment);
        }
        status.setEnvironment(environment);
        status.setLastHeartbeatAt(now);
        // A heartbeat always revives the logical agent, even if a shutdown hook reported offline.
        status.setOfflineAt(null);
        status.setOfflineReason(null);
        if (request.startedAt() != null) {
            status.setStartedAt(request.startedAt());
        }
        if (request.lastRefreshAt() != null) {
            status.setLastRefreshAt(request.lastRefreshAt());
        }
        status.setHeartbeatSeconds(clampHeartbeatSeconds(request.heartbeatSeconds()));
        status.setPid(request.pid());
        status.setHost(truncate(request.hostname(), 255));
        status.setLoadedRules(nonNegative(request.loadedRules()));
        status.setInstrumentedClasses(nonNegative(request.instrumentedClasses()));
        status.setVersion(truncate(request.version(), 64));

        List<AgentRuleStatus> statuses = request.ruleStatuses() == null ? List.of() : request.ruleStatuses();
        status.setRuleStatusesJson(jsonSupport.write(statuses));
        agentStatusRepository.save(status);

        applyRuleValidation(project.getId(), statuses, now);
    }

    /**
     * Graceful shutdown. The instanceId must match the last heartbeat so a delayed hook from an
     * old JVM cannot mark a newer restart of the same logical agent offline. Returns false when
     * the record or instance is unknown; the endpoint stays idempotent and still answers 202.
     */
    @Transactional
    public boolean offline(Project project, AgentOfflineRequest request) {
        Optional<AgentStatus> found = agentStatusRepository
                .findByProjectIdAndAgentId(project.getId(), request.agentId());
        if (found.isEmpty()) {
            return false;
        }
        AgentStatus status = found.get();
        if (request.instanceId() != null && !request.instanceId().isBlank()
                && status.getInstanceId() != null && !status.getInstanceId().isBlank()
                && !status.getInstanceId().equals(request.instanceId())) {
            log.info("Ignoring shutdown report for agent {} from stale instance {} (current {})",
                    request.agentId(), request.instanceId(), status.getInstanceId());
            return false;
        }
        status.setOfflineAt(Instant.now());
        status.setOfflineReason("SHUTDOWN");
        agentStatusRepository.save(status);
        return true;
    }

    /**
     * Deletes agent rows whose last heartbeat is older than the retention window. The cutoff is
     * far beyond the online TTL, so live agents can never be removed; only stale history is.
     */
    @Transactional
    public int cleanupOffline() {
        if (offlineRetentionDays <= 0) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(Duration.ofDays(offlineRetentionDays));
        long deleted = agentStatusRepository.deleteByLastHeartbeatAtBefore(cutoff);
        if (deleted > 0) {
            log.info("Cleaned {} agent record(s) with no heartbeat since {}", deleted, cutoff);
        }
        return (int) deleted;
    }

    /**
     * Marks every enabled rule of one environment as UNVERIFIED again. The agent validates rules
     * on its next refresh (default 3s) and reports back through the heartbeat, so this never needs
     * the agent to be online at request time.
     *
     * @return number of rules queued for revalidation
     */
    @Transactional
    public int revalidate(Long projectId, String environmentCode) {
        projectService.get(projectId);
        Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
        List<MethodMockRule> rules = methodRuleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId);
        for (MethodMockRule rule : rules) {
            rule.setValidationStatus("UNVERIFIED");
            rule.setValidationCode(null);
            rule.setValidationMessage("已请求重新校验，等待探针下一轮心跳");
            rule.setValidatedAt(null);
        }
        methodRuleRepository.saveAll(rules);
        return rules.size();
    }

    @Transactional(readOnly = true)
    public List<AgentStatusView> list(Long projectId) {
        Instant now = Instant.now();
        return agentStatusRepository.findByProjectIdOrderByLastHeartbeatAtDesc(projectId).stream()
                .map(status -> toView(status, now))
                .toList();
    }

    private AgentStatusView toView(AgentStatus status, Instant now) {
        long ttlSeconds = ttlSeconds(status);
        long ageSeconds = status.getLastHeartbeatAt() == null
                ? Long.MAX_VALUE / 1000
                : Math.max(0, Duration.between(status.getLastHeartbeatAt(), now).getSeconds());
        boolean online = status.getLastHeartbeatAt() != null && ageSeconds <= ttlSeconds
                && status.getOfflineAt() == null;
        String offlineReason;
        if (online) {
            offlineReason = null;
        } else if (status.getOfflineReason() != null) {
            offlineReason = status.getOfflineReason();
        } else {
            offlineReason = status.getLastHeartbeatAt() == null ? "NEVER_REPORTED" : "HEARTBEAT_TIMEOUT";
        }
        return new AgentStatusView(
                status.getId(),
                status.getProjectId(),
                status.getAgentId(),
                status.getInstanceId(),
                status.getEnvironment(),
                status.getRemoteIp(),
                status.getPid(),
                status.getHost(),
                status.getStartedAt(),
                status.getLastHeartbeatAt(),
                status.getLastRefreshAt(),
                status.getOfflineAt(),
                ageSeconds,
                ttlSeconds,
                online,
                offlineReason,
                status.getLoadedRules(),
                status.getInstrumentedClasses(),
                status.getVersion(),
                readRuleStatuses(status.getRuleStatusesJson()));
    }

    private long ttlSeconds(AgentStatus status) {
        if (configuredOfflineAfterSeconds > 0) {
            return configuredOfflineAfterSeconds;
        }
        int heartbeatSeconds = status.getHeartbeatSeconds() == null
                ? DEFAULT_HEARTBEAT_SECONDS : clampHeartbeatSeconds(status.getHeartbeatSeconds());
        return 3L * heartbeatSeconds;
    }

    private List<AgentRuleStatus> readRuleStatuses(String json) {
        try {
            return jsonSupport.readList(json, AgentRuleStatus.class);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private void applyRuleValidation(Long projectId, List<AgentRuleStatus> statuses, Instant reportedAt) {
        for (AgentRuleStatus reported : statuses) {
            if (reported == null || reported.ruleId() == null) {
                continue;
            }
            Optional<MethodMockRule> found = methodRuleRepository.findById(reported.ruleId());
            if (found.isEmpty() || !projectId.equals(found.get().getProjectId())) {
                continue;
            }
            MethodMockRule rule = found.get();
            String code = normalizeCode(reported.status());
            rule.setValidationCode(code);
            rule.setValidationStatus("VALID".equals(platformStatus(code)) ? "VALID" : "INVALID");
            rule.setValidationMessage(truncate(
                    reported.message() == null || reported.message().isBlank()
                            ? defaultMessage(code) : reported.message(),
                    1024));
            rule.setValidatedAt(reportedAt);
            methodRuleRepository.save(rule);
        }
    }

    private static String platformStatus(String code) {
        return "LOADED".equals(code) || "VALID".equals(code) ? "VALID" : "INVALID";
    }

    private static String normalizeCode(String status) {
        if (status == null || status.isBlank()) {
            return "VALIDATION_ERROR";
        }
        String value = status.trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "LOADED", "VALID", "CLASS_NOT_FOUND", "METHOD_NOT_FOUND",
                    "ARG_TYPE_MISMATCH", "VALIDATION_ERROR" -> value;
            default -> "VALIDATION_ERROR";
        };
    }

    private static String defaultMessage(String code) {
        return switch (code) {
            case "LOADED", "VALID" -> "类与方法已在探针 classpath 中找到";
            case "CLASS_NOT_FOUND" -> "探针 classpath 中不存在该类";
            case "METHOD_NOT_FOUND" -> "类存在，但不存在该方法名";
            case "ARG_TYPE_MISMATCH" -> "方法存在，但重载参数与规则参数匹配方式不兼容";
            default -> "探针校验失败";
        };
    }

    private static Integer nonNegative(Integer value) {
        return value == null ? 0 : Math.max(0, value);
    }

    private static int clampHeartbeatSeconds(Integer value) {
        if (value == null) {
            return DEFAULT_HEARTBEAT_SECONDS;
        }
        return Math.min(3600, Math.max(1, value));
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
