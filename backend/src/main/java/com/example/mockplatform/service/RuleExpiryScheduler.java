package com.example.mockplatform.service;

import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Flips expired rules to disabled and keeps the recycle bin within its 30-day window. Expiry is
 * also enforced at match time, so the up-to-60s delay before this job runs cannot serve stale
 * mocks.
 */
@Slf4j
@Component
public class RuleExpiryScheduler {

    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqRuleRepository mqRuleRepository;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final RuleRecycleService recycleService;

    public RuleExpiryScheduler(HttpMockRuleRepository httpRuleRepository,
                               MethodMockRuleRepository methodRuleRepository,
                               MqRuleRepository mqRuleRepository,
                               HttpRuleService httpRuleService,
                               MethodRuleService methodRuleService,
                               MqService mqService,
                               RuleRecycleService recycleService) {
        this.httpRuleRepository = httpRuleRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.recycleService = recycleService;
    }

    @Scheduled(initialDelay = 20_000, fixedDelay = 60_000)
    public void disableExpiredRules() {
        Instant now = Instant.now();
        for (var rule : httpRuleRepository.findByEnabledTrueAndExpiresAtBefore(now)) {
            try {
                httpRuleService.expire(rule.getId());
            } catch (RuntimeException e) {
                log.warn("Unable to expire HTTP rule {}: {}", rule.getId(), e.getMessage());
            }
        }
        for (var rule : methodRuleRepository.findByEnabledTrueAndExpiresAtBefore(now)) {
            try {
                methodRuleService.expire(rule.getId());
            } catch (RuntimeException e) {
                log.warn("Unable to expire method rule {}: {}", rule.getId(), e.getMessage());
            }
        }
        for (var rule : mqRuleRepository.findByEnabledTrueAndExpiresAtBefore(now)) {
            try {
                mqService.expireRule(rule.getId());
            } catch (RuntimeException e) {
                log.warn("Unable to expire MQ rule {}: {}", rule.getId(), e.getMessage());
            }
        }
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 6 * 60 * 60 * 1000L)
    public void purgeExpiredRecycleItems() {
        try {
            int purged = recycleService.purgeExpired();
            if (purged > 0) {
                log.info("Purged {} expired recycle-bin items", purged);
            }
        } catch (RuntimeException e) {
            log.warn("Unable to purge recycle bin: {}", e.getMessage());
        }
    }
}
