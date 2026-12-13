package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.repository.InvocationLogRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Read-only health report for the HTTP rules of one environment. It never changes a rule; the
 * report only points at conditions a user usually cannot see in the list view (expired,
 * expiring, unused, duplicate identities).
 */
@Service
public class HttpRuleDiagnosticsService {

    private static final Duration EXPIRING_SOON = Duration.ofHours(24);
    private static final Duration UNUSED_AFTER = Duration.ofDays(30);
    private static final Duration NEVER_HIT_GRACE = Duration.ofDays(7);

    private final HttpRuleService ruleService;
    private final InvocationLogRepository logRepository;

    public HttpRuleDiagnosticsService(HttpRuleService ruleService,
                                      InvocationLogRepository logRepository) {
        this.ruleService = ruleService;
        this.logRepository = logRepository;
    }

    public Map<String, Object> diagnose(Long projectId, String environmentCode) {
        List<HttpMockRule> rules = ruleService.list(projectId, environmentCode);
        Instant now = Instant.now();
        Map<Long, Instant> lastHits = lastHits(projectId, environmentCode);
        List<Map<String, Object>> issues = new ArrayList<>();

        Map<String, List<HttpMockRule>> groups = new LinkedHashMap<>();
        int expired = 0;
        int expiringSoon = 0;
        int disabled = 0;
        int activeCount = 0;
        int neverHit = 0;
        int stale = 0;

        for (HttpMockRule rule : rules) {
            Instant lastHit = lastHits.get(rule.getId());
            if (!rule.isEnabled()) {
                disabled++;
                issues.add(issue("DISABLED", "info", rule, lastHit,
                        "规则已禁用，调用不会命中", null));
            }
            if (rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now)) {
                expired++;
                issues.add(issue("EXPIRED", "error", rule, lastHit,
                        "规则已过期（" + rule.getExpiresAt() + "），即使启用也不会命中", null));
            } else if (rule.getExpiresAt() != null
                    && rule.getExpiresAt().isBefore(now.plus(EXPIRING_SOON))) {
                expiringSoon++;
                long hours = Math.max(1, Duration.between(now, rule.getExpiresAt()).toHours());
                issues.add(issue("EXPIRING_SOON", "warning", rule, lastHit,
                        "规则将在 " + hours + " 小时内过期", null));
            }
            boolean active = rule.isEnabled()
                    && (rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now));
            if (active) {
                activeCount++;
                if (lastHit == null) {
                    neverHit++;
                    if (rule.getCreatedAt() != null
                            && rule.getCreatedAt().isBefore(now.minus(NEVER_HIT_GRACE))) {
                        issues.add(issue("NEVER_HIT", "info", rule, null,
                                "创建超过 7 天且一次都未命中，可检查路径、方法或环境", null));
                    }
                } else if (lastHit.isBefore(now.minus(UNUSED_AFTER))) {
                    stale++;
                    issues.add(issue("UNUSED", "info", rule, lastHit,
                            "最近一次命中在 30 天以前", null));
                }
            }
            groups.computeIfAbsent(identity(rule), key -> new ArrayList<>()).add(rule);
        }

        int duplicateGroups = 0;
        for (List<HttpMockRule> group : groups.values()) {
            if (group.size() < 2) {
                continue;
            }
            duplicateGroups++;
            List<Long> related = group.stream().map(HttpMockRule::getId).toList();
            for (HttpMockRule rule : group) {
                issues.add(issue("DUPLICATE", "warning", rule, lastHits.get(rule.getId()),
                        "同一方法、路径与目标主机存在 " + group.size()
                                + " 条规则，请确认优先级和匹配条件符合预期",
                        related.stream().filter(id -> !Objects.equals(id, rule.getId())).toList()));
            }
        }

        issues.sort(Comparator
                .comparingInt((Map<String, Object> item) -> severityRank((String) item.get("severity")))
                .thenComparing(item -> (Long) item.get("ruleId")));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("rules", rules.size());
        summary.put("active", activeCount);
        summary.put("disabled", disabled);
        summary.put("expired", expired);
        summary.put("expiringSoon", expiringSoon);
        summary.put("neverHit", neverHit);
        summary.put("unused", stale);
        summary.put("duplicateGroups", duplicateGroups);
        summary.put("issues", issues.size());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("generatedAt", now.toString());
        result.put("environment", environmentCode);
        result.put("summary", summary);
        result.put("issues", issues);
        return result;
    }

    private Map<Long, Instant> lastHits(Long projectId, String environmentCode) {
        Map<Long, Instant> result = new LinkedHashMap<>();
        for (Object[] row : logRepository.lastHitByRule(projectId, "HTTP", environmentCode)) {
            result.put((Long) row[0], (Instant) row[1]);
        }
        return result;
    }

    private Map<String, Object> issue(String kind, String severity, HttpMockRule rule,
                                      Instant lastHit, String message, List<Long> relatedRuleIds) {
        Map<String, Object> issue = new LinkedHashMap<>();
        issue.put("kind", kind);
        issue.put("severity", severity);
        issue.put("ruleId", rule.getId());
        issue.put("ruleName", rule.getName());
        issue.put("method", rule.getMethod());
        issue.put("path", rule.getPath());
        issue.put("environmentId", rule.getEnvironmentId());
        issue.put("enabled", rule.isEnabled());
        issue.put("expiresAt", rule.getExpiresAt());
        issue.put("lastHitAt", lastHit);
        issue.put("message", message);
        if (relatedRuleIds != null && !relatedRuleIds.isEmpty()) {
            issue.put("relatedRuleIds", relatedRuleIds);
        }
        return issue;
    }

    private String identity(HttpMockRule rule) {
        String host = rule.getTargetHost() == null || rule.getTargetHost().isBlank()
                ? "" : rule.getTargetHost().trim().toLowerCase(Locale.ROOT);
        return (rule.getMethod() == null ? "" : rule.getMethod().toUpperCase(Locale.ROOT))
                + " " + rule.getPath() + " @" + host;
    }

    private static int severityRank(String severity) {
        return switch (severity) {
            case "error" -> 0;
            case "warning" -> 1;
            default -> 2;
        };
    }
}
