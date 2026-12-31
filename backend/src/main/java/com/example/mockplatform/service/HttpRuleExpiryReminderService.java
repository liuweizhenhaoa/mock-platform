package com.example.mockplatform.service;

import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 过期提醒（R31）：列出某环境里「近 N 天内已过期」以及「启用中且将在 N 天内过期」的规则，
 * 按责任人分组，让「规则快到期了找谁」有确定答案。只读，不修改任何规则，也不写调用日志。
 *
 * <p>口径刻意与自动停用调度器解耦：已过期的规则即使已被调度器停用也仍会出现在窗口内
 * （STATE=EXPIRED，方便找责任人续期或清理）；尚未过期但被手动停用的规则不提醒（已停用
 * 就不会因到期再改变命中）；过期超过窗口天数的只在规则体检里看。</p>
 *
 * <p>责任人解析优先级：规则责任人（{@code rule.owner}）→ 环境责任人（{@code environment.owner}）
 * → 项目负责人（{@code project.owner}）；都没有时归到「未指定责任人」。</p>
 */
@Service
public class HttpRuleExpiryReminderService {

    public static final int MIN_WINDOW_DAYS = 1;
    public static final int MAX_WINDOW_DAYS = 90;
    public static final int DEFAULT_WINDOW_DAYS = 7;

    private final HttpRuleService ruleService;
    private final ProjectService projectService;

    public HttpRuleExpiryReminderService(HttpRuleService ruleService, ProjectService projectService) {
        this.ruleService = ruleService;
        this.projectService = projectService;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> reminders(Long projectId, String environmentCode, int windowDays) {
        Project project = projectService.get(projectId);
        Environment environment = projectService.resolveEnvironment(projectId, environmentCode);
        List<HttpMockRule> rules = ruleService.list(projectId, environment.getCode());
        Instant now = Instant.now();
        Instant cutoff = now.plus(Duration.ofDays(windowDays));
        Instant floor = now.minus(Duration.ofDays(windowDays));

        record Row(HttpMockRule rule, Instant expiresAt, boolean expired, String owner, String ownerSource) {
        }
        List<Row> rows = new ArrayList<>();
        for (HttpMockRule rule : rules) {
            Instant expiresAt = rule.getExpiresAt();
            if (expiresAt == null) {
                continue;
            }
            boolean expired = !expiresAt.isAfter(now);
            if (expired) {
                // 已过期：窗口内（近 N 天内过期）都提醒，不受调度器是否已停用影响。
                if (expiresAt.isBefore(floor)) {
                    continue;
                }
            } else if (!rule.isEnabled() || expiresAt.isAfter(cutoff)) {
                // 未过期：只提醒仍启用且即将到期的规则。
                continue;
            }
            String owner;
            String ownerSource;
            if (notBlank(rule.getOwner())) {
                owner = rule.getOwner().trim();
                ownerSource = "RULE";
            } else if (notBlank(environment.getOwner())) {
                owner = environment.getOwner().trim();
                ownerSource = "ENVIRONMENT";
            } else if (notBlank(project.getOwner())) {
                owner = project.getOwner().trim();
                ownerSource = "PROJECT";
            } else {
                owner = null;
                ownerSource = "NONE";
            }
            rows.add(new Row(rule, expiresAt, expired, owner, ownerSource));
        }
        rows.sort(Comparator.comparing(Row::expiresAt)
                .thenComparing(row -> row.rule().getId() == null ? Long.MAX_VALUE : row.rule().getId()));

        List<Map<String, Object>> items = new ArrayList<>();
        int expired = 0;
        int upcoming = 0;
        int withoutOwner = 0;
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (Row row : rows) {
            HttpMockRule rule = row.rule();
            if (row.expired()) {
                expired++;
            } else {
                upcoming++;
            }
            if (row.owner() == null) {
                withoutOwner++;
            }
            long hoursLeft = Duration.between(now, row.expiresAt()).toHours();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", rule.getId());
            item.put("ruleName", rule.getName());
            item.put("method", rule.getMethod());
            item.put("path", rule.getPath());
            item.put("environment", environment.getCode());
            item.put("environmentName", environment.getName());
            item.put("expiresAt", row.expiresAt());
            item.put("hoursLeft", hoursLeft);
            item.put("state", row.expired() ? "EXPIRED" : "UPCOMING");
            item.put("owner", row.owner());
            item.put("ownerSource", row.ownerSource());
            items.add(item);

            String groupKey = row.owner() == null ? "" : row.owner();
            Map<String, Object> group = groups.computeIfAbsent(groupKey, key -> {
                Map<String, Object> created = new LinkedHashMap<>();
                created.put("owner", row.owner());
                created.put("ownerSource", row.ownerSource());
                created.put("total", 0);
                created.put("expired", 0);
                created.put("upcoming", 0);
                created.put("ruleIds", new ArrayList<Long>());
                return created;
            });
            group.put("total", ((Number) group.get("total")).intValue() + 1);
            if (row.expired()) {
                group.put("expired", ((Number) group.get("expired")).intValue() + 1);
            } else {
                group.put("upcoming", ((Number) group.get("upcoming")).intValue() + 1);
            }
            @SuppressWarnings("unchecked")
            List<Long> ruleIds = (List<Long>) group.get("ruleIds");
            ruleIds.add(rule.getId());
        }
        List<Map<String, Object>> byOwner = new ArrayList<>(groups.values());
        byOwner.sort(Comparator
                .comparingInt((Map<String, Object> group) -> group.get("owner") == null ? 1 : 0)
                .thenComparingInt(group -> -((Number) group.get("total")).intValue())
                .thenComparing(group -> group.get("owner") == null ? "" : String.valueOf(group.get("owner"))));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", items.size());
        summary.put("expired", expired);
        summary.put("upcoming", upcoming);
        summary.put("withoutOwner", withoutOwner);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", now.toString());
        result.put("projectId", projectId);
        result.put("environment", environment.getCode());
        result.put("windowDays", windowDays);
        result.put("summary", summary);
        result.put("byOwner", byOwner);
        result.put("items", items);
        return result;
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
