package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.entity.MockScenario;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.example.mockplatform.repository.MockScenarioRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 规则影响范围（R30）：停用 / 修改 / 删除一条 HTTP 规则前，先回答「谁在依赖这条规则」。
 *
 * <p>只读聚合三类依赖：</p>
 * <ul>
 *   <li>场景引用：同环境哪些场景把这条规则列为成员、是否当前生效场景正在用它；</li>
 *   <li>同接口竞争/接管：同环境同 method+path+targetHost 的其他规则，按平台真实匹配次序
 *       （priority desc, id asc）标注哪些先于它匹配、它停用后哪条最可能接管；</li>
 *   <li>近期流量：近 N 小时（默认 24）命中次数、故障注入次数、最近命中时间与最近 3 条 trace 证据，
 *       全部来自既有的 HTTP 调用日志，不额外写日志。</li>
 * </ul>
 *
 * <p>风险等级是确定性的读法：未生效（停用/过期/模板）=NONE；生效且近期有命中或被当前生效场景引用=HIGH；
 * 生效但只有其他场景引用或同接口竞争规则=MEDIUM；其余生效规则=LOW。</p>
 */
@Service
public class HttpRuleImpactService {

    public static final int DEFAULT_WINDOW_HOURS = 24;
    public static final int MIN_WINDOW_HOURS = 1;
    public static final int MAX_WINDOW_HOURS = 168;
    private static final int RECENT_LIMIT = 3;

    private final HttpMockRuleRepository ruleRepository;
    private final EnvironmentRepository environmentRepository;
    private final MockScenarioRepository scenarioRepository;
    private final InvocationLogRepository logRepository;
    private final JsonSupport jsonSupport;

    public HttpRuleImpactService(HttpMockRuleRepository ruleRepository,
                                 EnvironmentRepository environmentRepository,
                                 MockScenarioRepository scenarioRepository,
                                 InvocationLogRepository logRepository,
                                 JsonSupport jsonSupport) {
        this.ruleRepository = ruleRepository;
        this.environmentRepository = environmentRepository;
        this.scenarioRepository = scenarioRepository;
        this.logRepository = logRepository;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public HttpMockRule requireRule(Long projectId, Long ruleId) {
        return ruleRepository.findById(ruleId)
                .filter(rule -> Objects.equals(rule.getProjectId(), projectId))
                .orElseThrow(() -> new NotFoundException(
                        "HTTP 规则 #" + ruleId + " 不存在或不属于该项目"));
    }

    @Transactional(readOnly = true)
    public String environmentCode(HttpMockRule rule) {
        if (rule.getEnvironmentId() == null) {
            return "";
        }
        return environmentRepository.findById(rule.getEnvironmentId())
                .map(Environment::getCode)
                .orElseThrow(() -> new NotFoundException(
                        "规则 #" + rule.getId() + " 所属环境已不存在"));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> impact(Long projectId, HttpMockRule rule, String environmentCode, int hours) {
        Instant now = Instant.now();
        Instant since = now.minus(hours, ChronoUnit.HOURS);
        boolean active = isActive(rule, now);
        Environment environment = rule.getEnvironmentId() == null
                ? null : environmentRepository.findById(rule.getEnvironmentId()).orElse(null);

        // 1) 近期流量
        long hits = 0;
        long faultHits = 0;
        Instant lastHitAt = null;
        List<Map<String, Object>> recent = new ArrayList<>();
        if (!environmentCode.isBlank() && rule.getId() != null) {
            hits = logRepository.countHitsForRule(projectId, rule.getId(), environmentCode, since);
            for (Object[] row : logRepository.faultCountsByRule(
                    projectId, "HTTP", environmentCode, since, HttpMockService.FAULT_SUMMARY_PREFIX + "%")) {
                if (row[0] != null && Objects.equals(((Number) row[0]).longValue(), rule.getId())) {
                    faultHits = ((Number) row[1]).longValue();
                }
            }
            for (Object[] row : logRepository.lastHitByRule(projectId, "HTTP", environmentCode)) {
                if (row[0] != null && Objects.equals(((Number) row[0]).longValue(), rule.getId())
                        && row[1] instanceof Instant instant) {
                    lastHitAt = instant;
                }
            }
            for (InvocationLog log : logRepository.recentHitsForRule(
                    projectId, rule.getId(), environmentCode, PageRequest.of(0, RECENT_LIMIT))) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("logId", log.getId());
                row.put("traceId", log.getTraceId());
                row.put("clientTraceId", log.getClientTraceId());
                row.put("createdAt", log.getCreatedAt());
                row.put("method", log.getHttpMethod());
                row.put("path", log.getRequestPath());
                row.put("query", log.getRequestQuery());
                row.put("responseSummary", log.getResponseSummary());
                recent.add(row);
            }
        }

        // 2) 场景引用（同环境）
        List<MockScenario> referencing = new ArrayList<>();
        Long activeScenarioId = environment == null ? null : environment.getActiveScenarioId();
        String activeScenarioName = null;
        if (environment != null) {
            for (MockScenario scenario : scenarioRepository
                    .findByProjectIdAndEnvironmentIdOrderByIdAsc(projectId, environment.getId())) {
                if (scenario.getId() != null && scenario.getId().equals(activeScenarioId)) {
                    activeScenarioName = scenario.getName();
                }
                if (referencesRule(scenario, rule.getId())) {
                    referencing.add(scenario);
                }
            }
        }
        List<Map<String, Object>> scenarios = new ArrayList<>();
        boolean usedByCurrentScenario = false;
        for (MockScenario scenario : referencing) {
            boolean current = activeScenarioId != null && activeScenarioId.equals(scenario.getId());
            if (current) {
                usedByCurrentScenario = true;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", scenario.getId());
            item.put("name", scenario.getName());
            item.put("current", current);
            item.put("description", scenario.getDescription());
            scenarios.add(item);
        }

        // 3) 同接口竞争 / 接管
        List<Map<String, Object>> competitorRows = new ArrayList<>();
        Map<String, Object> nextActive = null;
        List<String> evaluatedBeforeRules = new ArrayList<>();
        if (environment != null) {
            List<HttpMockRule> sameInterface = ruleRepository
                    .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environment.getId())
                    .stream()
                    .filter(candidate -> !Objects.equals(candidate.getId(), rule.getId()))
                    .filter(candidate -> sameInterface(rule, candidate))
                    .toList();
            int selfOrder = precedenceOrder(rule, sameInterface);
            for (int index = 0; index < sameInterface.size(); index++) {
                HttpMockRule candidate = sameInterface.get(index);
                boolean candidateActive = isActive(candidate, now);
                // selfOrder 以「在候选列表中的插入位置」表示本规则在同接口规则中的匹配次序
                int candidateOrder = index < selfOrder ? index : index + 1;
                boolean before = candidateOrder < selfOrder;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ruleId", candidate.getId());
                row.put("ruleName", candidate.getName());
                row.put("priority", candidate.getPriority());
                row.put("enabled", candidate.isEnabled());
                row.put("active", candidateActive);
                row.put("evaluatedBefore", before && candidateActive);
                row.put("expiresAt", candidate.getExpiresAt());
                competitorRows.add(row);
                if (before && candidateActive) {
                    evaluatedBeforeRules.add("#" + candidate.getId() + "「" + candidate.getName() + "」");
                }
                if (!before && candidateActive && nextActive == null) {
                    nextActive = new LinkedHashMap<>();
                    nextActive.put("ruleId", candidate.getId());
                    nextActive.put("ruleName", candidate.getName());
                    nextActive.put("priority", candidate.getPriority());
                }
            }
        }

        // 4) 风险等级 + 中文结论
        String riskLevel;
        if (!active) {
            riskLevel = "NONE";
        } else if (usedByCurrentScenario || hits > 0) {
            riskLevel = "HIGH";
        } else if (!scenarios.isEmpty() || !competitorRows.isEmpty()) {
            riskLevel = "MEDIUM";
        } else {
            riskLevel = "LOW";
        }
        List<String> warnings = new ArrayList<>();
        if (!rule.isEnabled()) {
            warnings.add("规则已停用，停用/删除不会减少当前命中。");
        } else if (!active) {
            warnings.add("规则已过期（" + rule.getExpiresAt() + "），当前不参与匹配。");
        }
        if (active) {
            if (hits > 0) {
                StringBuilder text = new StringBuilder();
                text.append("近 ").append(hours).append(" 小时命中 ").append(hits).append(" 次");
                if (faultHits > 0) {
                    text.append("（其中故障注入 ").append(faultHits).append(" 次）");
                }
                if (nextActive != null) {
                    text.append("；停用或删除后，后续请求将由 #").append(nextActive.get("ruleId"))
                            .append("「").append(nextActive.get("ruleName")).append("」等后续规则接管");
                } else {
                    text.append("；同接口没有排在后面的生效规则可接管，未命中时回落真实服务（/mock 入口返回 404）");
                }
                text.append("。");
                warnings.add(text.toString());
            } else if (lastHitAt != null) {
                warnings.add("近 " + hours + " 小时没有命中记录（最近一次命中在 " + lastHitAt + "）。");
            } else {
                warnings.add("近 " + hours + " 小时没有命中记录，也没有历史命中。");
            }
        }
        if (usedByCurrentScenario) {
            warnings.add("当前生效场景「" + (activeScenarioName == null ? "-" : activeScenarioName)
                    + "」引用了这条规则；停用后该场景对应接口会回落到兜底 Case。");
        }
        if (!referencing.isEmpty() && !usedByCurrentScenario) {
            List<String> names = referencing.stream().map(MockScenario::getName).limit(5).toList();
            warnings.add(referencing.size() + " 个场景引用了这条规则：" + String.join("、", names)
                    + (referencing.size() > names.size() ? " 等" : "") + "。");
        } else if (referencing.size() > 1) {
            long others = referencing.size() - 1L;
            warnings.add("另有 " + others + " 个场景也引用了这条规则。");
        }
        if (!evaluatedBeforeRules.isEmpty()) {
            warnings.add("同接口有 " + evaluatedBeforeRules.size() + " 条更高优先级生效规则先于它匹配："
                    + String.join("、", evaluatedBeforeRules.stream().limit(5).toList())
                    + (evaluatedBeforeRules.size() > 5 ? " 等" : "") + "。");
        }
        if (competitorRows.isEmpty()) {
            warnings.add("同环境没有其他同 method/path/targetHost 的规则。");
        }

        String summary = summaryFor(riskLevel, active, hits, usedByCurrentScenario, activeScenarioName,
                nextActive, scenarios.size(), hours);

        Map<String, Object> traffic = new LinkedHashMap<>();
        traffic.put("windowHours", hours);
        traffic.put("hits", hits);
        traffic.put("faultHits", faultHits);
        traffic.put("lastHitAt", lastHitAt);
        traffic.put("recent", recent);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", now.toString());
        result.put("projectId", projectId);
        result.put("ruleId", rule.getId());
        result.put("ruleName", rule.getName());
        result.put("method", rule.getMethod());
        result.put("path", rule.getPath());
        result.put("targetHost", rule.getTargetHost());
        result.put("environmentId", rule.getEnvironmentId());
        result.put("environment", environmentCode);
        result.put("enabled", rule.isEnabled());
        result.put("expiresAt", rule.getExpiresAt());
        result.put("active", active);
        result.put("riskLevel", riskLevel);
        result.put("riskLabel", riskLabel(riskLevel));
        result.put("summary", summary);
        result.put("traffic", traffic);
        result.put("scenarios", scenarios);
        result.put("currentScenario", usedByCurrentScenario
                ? Map.of("id", activeScenarioId, "name", activeScenarioName == null ? "" : activeScenarioName)
                : null);
        result.put("competitors", competitorRows);
        result.put("nextActive", nextActive);
        result.put("warnings", warnings);
        return result;
    }

    private static String riskLabel(String level) {
        return switch (level) {
            case "HIGH" -> "影响较高";
            case "MEDIUM" -> "有一定影响";
            case "LOW" -> "影响较低";
            default -> "无流量影响";
        };
    }

    private String summaryFor(String riskLevel, boolean active, long hits, boolean usedByCurrentScenario,
                              String activeScenarioName, Map<String, Object> nextActive, int scenarioCount,
                              int hours) {
        if (!active) {
            return "规则当前未生效（已停用或已过期），修改或删除不影响线上命中。";
        }
        StringBuilder text = new StringBuilder(riskLabel(riskLevel)).append("：");
        if (usedByCurrentScenario) {
            text.append("当前生效场景「").append(activeScenarioName).append("」正在引用");
            if (hits > 0) {
                text.append("，近 ").append(hours).append(" 小时命中 ").append(hits).append(" 次");
            }
        } else if (hits > 0) {
            text.append("近 ").append(hours).append(" 小时命中 ").append(hits).append(" 次");
        } else if (scenarioCount > 0) {
            text.append(scenarioCount).append(" 个场景引用，但近 ").append(hours).append(" 小时没有命中");
        } else {
            text.append("近 ").append(hours).append(" 小时没有命中，也没有场景引用");
        }
        if (nextActive != null) {
            text.append("；停用后由 #").append(nextActive.get("ruleId")).append("「")
                    .append(nextActive.get("ruleName")).append("」等后续规则接管。");
        } else {
            text.append("；同接口没有后续生效规则可接管，未命中时回落真实服务（/mock 入口返回 404）。");
        }
        return text.toString();
    }

    private static boolean isActive(HttpMockRule rule, Instant now) {
        if (!rule.isEnabled()) {
            return false;
        }
        return rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now);
    }

    private static boolean sameInterface(HttpMockRule left, HttpMockRule right) {
        String leftMethod = left.getMethod() == null ? "" : left.getMethod().trim().toUpperCase(Locale.ROOT);
        String rightMethod = right.getMethod() == null ? "" : right.getMethod().trim().toUpperCase(Locale.ROOT);
        String leftPath = left.getPath() == null ? "" : left.getPath().trim();
        String rightPath = right.getPath() == null ? "" : right.getPath().trim();
        return leftMethod.equals(rightMethod) && leftPath.equals(rightPath)
                && hostOf(left).equals(hostOf(right));
    }

    private static String hostOf(HttpMockRule rule) {
        String host = rule.getTargetHost() == null ? "" : rule.getTargetHost().trim().toLowerCase(Locale.ROOT);
        return host;
    }

    /**
     * 本规则在「同接口其他规则列表」中的插入位置：按 priority desc, id asc 比较。
     * 返回 0..others.size()，用于判断每个候选排在它前面还是后面。
     */
    private static int precedenceOrder(HttpMockRule rule, List<HttpMockRule> others) {
        int position = 0;
        for (HttpMockRule candidate : others) {
            if (comparePrecedence(candidate, rule) < 0) {
                position++;
            }
        }
        return position;
    }

    /** 平台真实匹配次序：priority 降序，id 升序。 */
    private static int comparePrecedence(HttpMockRule left, HttpMockRule right) {
        Comparator<HttpMockRule> comparator = Comparator
                .comparingInt(HttpMockRule::getPriority).reversed()
                .thenComparingLong(rule -> rule.getId() == null ? Long.MAX_VALUE : rule.getId());
        return comparator.compare(left, right);
    }

    private boolean referencesRule(MockScenario scenario, Long ruleId) {
        if (ruleId == null || scenario.getItemsJson() == null || scenario.getItemsJson().isBlank()) {
            return false;
        }
        JsonNode items = jsonSupport.readTreeStrictOrNull(scenario.getItemsJson());
        if (items == null || !items.isArray()) {
            return false;
        }
        for (JsonNode item : items) {
            JsonNode id = item.path("ruleId");
            if (id.isNumber() && id.asLong() == ruleId) {
                return true;
            }
        }
        return false;
    }
}
