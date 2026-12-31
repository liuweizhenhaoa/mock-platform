package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.entity.InvocationLog;
import com.example.mockplatform.repository.InvocationLogRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 请求级追踪解释（R28）：给一个追踪号（{@code X-Mock-Trace-Id} 或调用方 {@code X-Trace-Id}），
 * 用落库的调用日志 + diagnostics 还原「这次请求命中了哪条规则 / 为什么没命中 / 最接近的候选差在哪」。
 *
 * <p>只读、不改日志、不重放请求；没有 diagnostics 的旧日志仍给出命中/未命中结论与原因码文案。</p>
 */
@Service
public class RequestTraceService {

    private static final int LOOKUP_LIMIT = 10;
    private static final int NEAREST_LIMIT = 3;

    private static final Map<String, String> MISS_REASON_LABELS = Map.ofEntries(
            Map.entry("NO_RULE", "当前环境没有匹配规则：规则可能未创建、已停用或已过期。"),
            Map.entry("NO_RULE_MATCHED", "当前环境下没有规则匹配这个请求。"),
            Map.entry("PATH_MISMATCH", "请求路径与规则路径不一致。"),
            Map.entry("METHOD_MISMATCH", "请求方法与规则配置的方法不一致。"),
            Map.entry("QUERY_MISMATCH", "路径命中了规则，但 Query 参数条件不匹配。"),
            Map.entry("HEADER_MISMATCH", "请求头条件不匹配，检查是否缺少规则要求的 Header。"),
            Map.entry("HEADERS_MISMATCH", "请求头条件不匹配，检查是否缺少规则要求的 Header。"),
            Map.entry("IP_MISMATCH", "来源 IP 不在规则允许的范围内。"),
            Map.entry("BODY_MISMATCH", "请求体与规则配置的 Body 条件不匹配。"),
            Map.entry("BODY_INVALID", "请求体无法按规则要求解析。"),
            Map.entry("BODY_TOO_LARGE", "请求体超过规则允许的大小。"),
            Map.entry("CONDITIONS_MISMATCH", "自定义匹配条件（matchConditions）不满足。"),
            Map.entry("ENV_NOT_FOUND", "X-Mock-Env 环境编码不存在或当前账号无权访问（编码区分大小写）。"),
            Map.entry("MISSING_ENV", "请求缺少 X-Mock-Env 头，Mock 不会自动使用默认环境。"),
            Map.entry("PRODUCTION_ENVIRONMENT", "当前环境标记为生产环境，平台禁止 Mock。"),
            Map.entry("PROJECT_NOT_FOUND", "项目编码不存在，请检查入口 URL。"));

    private final InvocationLogRepository logRepository;
    private final JsonSupport jsonSupport;

    public RequestTraceService(InvocationLogRepository logRepository, JsonSupport jsonSupport) {
        this.logRepository = logRepository;
        this.jsonSupport = jsonSupport;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> explain(Long projectId, String rawTraceId, List<String> scopedEnvironments) {
        String traceId = rawTraceId == null ? "" : rawTraceId.trim();
        if (traceId.isEmpty()) {
            throw new IllegalArgumentException("追踪号不能为空");
        }
        if (traceId.length() > 128) {
            throw new IllegalArgumentException("追踪号最长 128 个字符");
        }
        List<InvocationLog> rows = logRepository.findByTrace(projectId, traceId,
                PageRequest.of(0, LOOKUP_LIMIT));
        InvocationLog log = null;
        for (InvocationLog row : rows) {
            if (scopedEnvironments == null) {
                log = row;
                break;
            }
            if (row.getEnvironment() != null && scopedEnvironments.contains(row.getEnvironment())) {
                log = row;
                break;
            }
        }
        if (log == null) {
            throw new NotFoundException("未找到追踪号「" + traceId + "」对应的调用记录（可能已过期清理或不属于当前项目）");
        }
        return view(projectId, traceId, log);
    }

    private Map<String, Object> view(Long projectId, String requestedTraceId, InvocationLog log) {
        Map<String, Object> diagnostics = parseDiagnostics(log.getDiagnostics());
        List<Map<String, Object>> candidates = candidatesOf(diagnostics);
        int candidatesTotal = diagnostics != null && diagnostics.get("totalRules") instanceof Number n
                ? n.intValue() : candidates.size();
        boolean matched = log.isMatched();
        // 命中时不需要「最接近候选」，只有未命中才给出候选排序
        List<Map<String, Object>> nearest = matched ? List.of() : nearestOf(candidates, NEAREST_LIMIT);
        String missReason = log.getMissReason();
        String missLabel = missReason == null || missReason.isBlank()
                ? null : MISS_REASON_LABELS.getOrDefault(missReason.toUpperCase(Locale.ROOT), missReason);

        Map<String, Object> explanation = new LinkedHashMap<>();
        explanation.put("outcome", matched ? "HIT" : "MISS");
        if (matched) {
            explanation.put("title", "命中规则 #" + log.getRuleId() + "「" + safe(log.getRuleName()) + "」");
            StringBuilder detail = new StringBuilder("请求命中规则 #")
                    .append(log.getRuleId()).append("「").append(safe(log.getRuleName())).append("」");
            if (log.getHttpMethod() != null || log.getRequestPath() != null) {
                detail.append("（").append(safe(log.getHttpMethod())).append(" ")
                        .append(safe(log.getRequestPath())).append("）");
            }
            detail.append("。");
            if (diagnostics != null && diagnostics.get("scenario") != null) {
                detail.append("本次请求在生效场景下应答，诊断里的 scenario 字段记录了注入的 Case 与变量。");
            }
            explanation.put("detail", detail.toString());
        } else {
            explanation.put("title", "未命中任何规则（" + safe(missReason == null ? "UNKNOWN" : missReason) + "）");
            StringBuilder detail = new StringBuilder(missLabel == null ? "请求没有命中任何 Mock 规则。" : missLabel);
            if (nearest.isEmpty()) {
                detail.append(candidatesTotal == 0 ? " 当前环境下没有可用的生效规则。" : " 没有可作为候选的规则。");
            } else {
                Map<String, Object> top = nearest.get(0);
                // nearest 行是紧凑结构（firstFailure 直接成键），没有 failedConditions
                Object failure = top.get("firstFailure") != null
                        ? top.get("firstFailure") : firstFailureMessage(top);
                detail.append(" 最接近的候选是 #").append(top.get("ruleId"))
                        .append("「").append(safe(top.get("ruleName"))).append("」");
                if (failure == null) {
                    detail.append("：条件全部满足但未被选中，可能已停用、已过期或被更高优先级规则遮蔽。");
                } else {
                    detail.append("：").append(failure).append("。");
                }
            }
            explanation.put("detail", detail.toString());
        }
        explanation.put("nearest", nearest);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", projectId);
        out.put("traceId", log.getTraceId());
        out.put("requestedTraceId", requestedTraceId);
        out.put("clientTraceId", log.getClientTraceId());
        out.put("logId", log.getId());
        out.put("type", log.getType());
        out.put("environment", log.getEnvironment());
        out.put("method", log.getHttpMethod());
        out.put("path", log.getRequestPath() != null ? log.getRequestPath() : log.getTarget());
        out.put("query", log.getRequestQuery());
        out.put("matched", matched);
        out.put("outcome", matched ? "HIT" : "MISS");
        out.put("ruleId", log.getRuleId());
        out.put("ruleName", log.getRuleName());
        out.put("ruleOwner", log.getRuleOwner());
        out.put("missReason", missReason);
        out.put("missReasonLabel", missLabel);
        out.put("responseSummary", log.getResponseSummary());
        out.put("durationMs", log.getDurationMs());
        out.put("createdAt", log.getCreatedAt() == null ? null : log.getCreatedAt().toString());
        out.put("candidatesTotal", candidatesTotal);
        out.put("candidates", candidates);
        out.put("scenario", diagnostics == null ? null : diagnostics.get("scenario"));
        out.put("fallbackToReal", !matched && "HTTP".equalsIgnoreCase(log.getType()));
        out.put("explanation", explanation);
        return out;
    }

    private Map<String, Object> parseDiagnostics(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return jsonSupport.read(raw, new TypeReference<LinkedHashMap<String, Object>>() {
            });
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> candidatesOf(Map<String, Object> diagnostics) {
        if (diagnostics == null || !(diagnostics.get("candidates") instanceof List<?> raw)) {
            return List.of();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object item : raw) {
            if (item instanceof Map<?, ?> map) {
                rows.add((Map<String, Object>) map);
            }
        }
        return rows;
    }

    /** 与未命中响应同口径：按失败条件数升序（稳定排序保留原优先级次序），只取前 N 条。 */
    static List<Map<String, Object>> nearestOf(List<Map<String, Object>> candidates, int limit) {
        List<Map<String, Object>> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingInt(row -> row.get("failedConditions") instanceof List<?> f
                ? f.size() : 0));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : sorted) {
            if (out.size() >= limit) {
                break;
            }
            int failedCount = row.get("failedConditions") instanceof List<?> f ? f.size() : 0;
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("ruleId", row.get("ruleId"));
            compact.put("ruleName", row.get("ruleName"));
            compact.put("method", row.get("method"));
            compact.put("path", row.get("path"));
            compact.put("failedCount", failedCount);
            Object firstFailure = firstFailureMessage(row);
            if (firstFailure != null) {
                compact.put("firstFailure", firstFailure);
            }
            if (row.get("shadowedBy") != null) {
                compact.put("shadowedBy", row.get("shadowedBy"));
                compact.put("shadowedByName", row.get("shadowedByName"));
            }
            out.add(compact);
        }
        return out;
    }

    private static Object firstFailureMessage(Map<String, Object> candidate) {
        if (candidate.get("failedConditions") instanceof List<?> failures && !failures.isEmpty()
                && failures.get(0) instanceof Map<?, ?> first) {
            Object message = first.get("message");
            return message == null ? null : String.valueOf(message);
        }
        return null;
    }

    private static String safe(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
