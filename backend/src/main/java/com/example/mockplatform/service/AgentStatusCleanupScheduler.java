package com.example.mockplatform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Removes stale agent rows. The retention window is far longer than the online TTL, so an
 * online agent is never deleted; only history beyond {@code mock.agent.retention-days} is.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "mock.agent.cleanup.enabled", havingValue = "true", matchIfMissing = true)
public class AgentStatusCleanupScheduler {

    private final AgentStatusService agentStatusService;

    public AgentStatusCleanupScheduler(AgentStatusService agentStatusService) {
        this.agentStatusService = agentStatusService;
    }

    @Scheduled(cron = "${mock.agent.cleanup.cron:0 40 3 * * *}")
    public void cleanup() {
        try {
            agentStatusService.cleanupOffline();
        } catch (RuntimeException e) {
            log.warn("Scheduled agent-status cleanup failed: {}", e.getMessage());
        }
    }
}
