package com.example.mockplatform.service;

import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Single source of truth for "which method rule would this invocation hit, and why not".
 *
 * <p>Two consumers share it: the agent hit-report diagnostics (explains a real, already-executed
 * call, so the matched rule comes from the agent) and the log-replay dry run (re-evaluates a
 * recorded invocation against the <em>current</em> rules, so the matched rule is derived here).
 * Keeping one builder means the evidence chain in the console never drifts from what the agent
 * actually selected.
 */
@Service
public class MethodEvaluationService {

    private static final int CANDIDATE_LIMIT = 10;
    private static final int DIAGNOSTIC_VALUE_LIMIT = 200;

    private final MethodMockRuleRepository methodRuleRepository;

    public MethodEvaluationService(MethodMockRuleRepository methodRuleRepository) {
        this.methodRuleRepository = methodRuleRepository;
    }

    /**
     * Diagnostics for a real agent hit: candidates are the class/method-matched rules in agent
     * order, and {@code matchedRuleId} marks the rule the agent actually applied.
     */
    public Map<String, Object> diagnostics(Long projectId, Long environmentId, String className,
                                           String methodName, String args, Long matchedRuleId) {
        return build(projectId, environmentId, className, methodName, args, matchedRuleId, false);
    }

    /**
     * Dry-run replay of a recorded invocation: the winner is computed from the current rules
     * (enabled, not expired, argument condition passing, in agent priority order), so a miss in
     * the log can be re-checked after rule edits without a live agent call.
     */
    public Map<String, Object> dryRun(Long projectId, Long environmentId, String className,
                                      String methodName, String args) {
        return build(projectId, environmentId, className, methodName, args, null, true);
    }

    private Map<String, Object> build(Long projectId, Long environmentId, String className,
                                      String methodName, String args, Long actualMatchedRuleId,
                                      boolean dryRun) {
        List<MethodMockRule> rules = methodRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId)
                .stream()
                .filter(r -> className != null && className.equals(r.getClassName()))
                .filter(r -> methodName != null && methodName.equals(r.getMethodName()))
                .toList();

        Instant now = Instant.now();
        Long derivedMatch = null;
        MethodMockRule derivedRule = null;
        if (dryRun) {
            for (MethodMockRule rule : rules) {
                boolean expired = rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now);
                if (!rule.isEnabled() || expired) {
                    continue;
                }
                if (argFailure(rule, args) == null) {
                    derivedMatch = rule.getId();
                    derivedRule = rule;
                    break;
                }
            }
        }
        Long matchedRuleId = dryRun ? derivedMatch : actualMatchedRuleId;

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", "METHOD");
        root.put("className", className);
        root.put("methodName", methodName);
        root.put("args", snippet(args));
        root.put("totalCandidates", rules.size());
        root.put("matchedRuleId", matchedRuleId);

        List<Map<String, Object>> candidates = new ArrayList<>();
        for (MethodMockRule rule : rules.stream().limit(CANDIDATE_LIMIT).toList()) {
            Map<String, Object> candidate = new LinkedHashMap<>();
            candidate.put("ruleId", rule.getId());
            candidate.put("ruleName", ruleLabel(rule));
            candidate.put("argMatchType", rule.getArgMatchType());
            candidate.put("expected", snippet(rule.getArgMatchValue()));
            candidate.put("actual", snippet(args));
            candidate.put("priority", rule.getPriority());
            candidate.put("enabled", rule.isEnabled());
            boolean expired = rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now);
            List<Map<String, Object>> failures = new ArrayList<>();
            if (!rule.isEnabled()) {
                failures.add(condition("RULE", "enabled", "true", "false",
                        "规则已停用，不参与匹配"));
            } else if (dryRun && expired) {
                // The agent only ever receives unexpired rules, so expiry is a real rejection
                // reason in the dry run and must be visible there.
                failures.add(condition("RULE", "expiresAt", "未来时间", String.valueOf(rule.getExpiresAt()),
                        "规则已过期，不参与匹配"));
            } else {
                String failure = argFailure(rule, args);
                if (failure != null) {
                    failures.add(condition("ARGS", rule.getArgMatchType(), rule.getArgMatchValue(),
                            args, "参数条件未满足：" + failure));
                }
            }
            boolean isMatched = matchedRuleId != null && matchedRuleId.equals(rule.getId());
            candidate.put("matched", isMatched);
            candidate.put("failedConditions", isMatched ? List.of() : failures);
            candidates.add(candidate);
        }
        root.put("candidates", candidates);
        if (rules.isEmpty()) {
            root.put("hint", "当前环境没有匹配该类名/方法名的规则");
        }
        if (dryRun) {
            root.put("mode", "DRY_RUN");
            root.put("wouldMatch", derivedMatch != null);
            root.put("matchedRuleName", derivedRule == null ? null : ruleLabel(derivedRule));
            root.put("returnJson", derivedRule == null ? null : snippet(derivedRule.getReturnJson()));
            if (derivedMatch == null) {
                root.put("missReason", rules.isEmpty() ? "NO_RULE" : "NO_MATCH_NOW");
                if (derivedRule == null && !rules.isEmpty()) {
                    root.put("hint", "该类名/方法名有规则，但按当前规则与参数没有命中（可能已停用、已过期或参数条件不符）");
                }
            }
        }
        return root;
    }

    /** Mirrors the agent-side argument condition; null means the condition passes. */
    static String argFailure(MethodMockRule rule, String args) {
        String matchType = rule.getArgMatchType() == null ? "NONE" : rule.getArgMatchType().toUpperCase();
        String expected = rule.getArgMatchValue();
        String actual = args == null ? "" : args;
        return switch (matchType) {
            case "NONE" -> null;
            case "EQUALS" -> expected != null && actual.equals(expected)
                    ? null : "需要与期望值完全相等";
            case "CONTAINS" -> expected != null && actual.contains(expected)
                    ? null : "需要包含期望值";
            case "REGEX" -> {
                try {
                    yield expected != null && Pattern.compile(expected).matcher(actual).find()
                            ? null : "正则未命中";
                } catch (RuntimeException e) {
                    yield "正则表达式无效";
                }
            }
            default -> "未知的匹配类型 " + matchType;
        };
    }

    static String ruleLabel(MethodMockRule rule) {
        String match = rule.getArgMatchType() == null ? "NONE" : rule.getArgMatchType();
        if (rule.getArgMatchValue() == null || rule.getArgMatchValue().isBlank()) {
            return rule.getMethodName() + " [" + match + "]";
        }
        return rule.getMethodName() + " [" + match + "=" + rule.getArgMatchValue() + "]";
    }

    static Map<String, Object> condition(String type, String key, String expected,
                                         String actual, String message) {
        Map<String, Object> condition = new LinkedHashMap<>();
        condition.put("type", type);
        condition.put("key", key);
        condition.put("expected", snippet(expected));
        condition.put("actual", snippet(actual));
        condition.put("message", message);
        return condition;
    }

    static String snippet(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= DIAGNOSTIC_VALUE_LIMIT
                ? value : value.substring(0, DIAGNOSTIC_VALUE_LIMIT) + "...";
    }
}
