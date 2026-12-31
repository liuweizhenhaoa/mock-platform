package com.example.mockplatform.service;

import com.example.mockplatform.entity.HttpMockRule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 重复规则检测（R33）：在当前环境的「生效规则」里找三类问题——
 * <ul>
 *   <li>{@code IDENTICAL}：匹配条件完全相同（方法、路径、目标主机、请求头 / 查询 / 请求体与条件都一致），
 *       按优先级与 id 排序后一条先命中，另一条永远不会被选中；</li>
 *   <li>{@code SHADOWED}：前一条规则没有请求头 / 查询 / 请求体 / 来源 IP 等额外条件（更宽），且优先级更高，
 *       后一条规则的条件更严格——满足后者的请求一定先被前者命中；</li>
 *   <li>{@code SAME_RESPONSE}：条件不同但响应配置完全相同，提醒确认是否漏改响应。</li>
 * </ul>
 * 只读；只分析启用且未过期的规则（停用 / 过期规则在规则体检里看）。为保持可解释性，
 * 遮蔽判定只做「约束子集」的保守推断，不解析正则、不等价推导条件算子。
 */
@Service
public class HttpRuleDuplicateService {

    private static final String IDENTICAL = "IDENTICAL";
    private static final String SHADOWED = "SHADOWED";
    private static final String SAME_RESPONSE = "SAME_RESPONSE";

    private final HttpRuleService ruleService;
    private final ObjectMapper objectMapper;

    public HttpRuleDuplicateService(HttpRuleService ruleService, ObjectMapper objectMapper) {
        this.ruleService = ruleService;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> duplicates(Long projectId, String environmentCode) {
        List<HttpMockRule> rules = ruleService.list(projectId, environmentCode);
        Instant now = Instant.now();
        List<HttpMockRule> active = new ArrayList<>();
        int inactive = 0;
        for (HttpMockRule rule : rules) {
            boolean live = rule.isEnabled() && (rule.getExpiresAt() == null || rule.getExpiresAt().isAfter(now));
            if (live) {
                active.add(rule);
            } else {
                inactive++;
            }
        }
        active.sort(Comparator
                .comparingInt(HttpMockRule::getPriority).reversed()
                .thenComparing(HttpMockRule::getId, Comparator.nullsLast(Comparator.naturalOrder())));

        Map<String, List<HttpMockRule>> byIdentity = new TreeMap<>();
        for (HttpMockRule rule : active) {
            byIdentity.computeIfAbsent(identityKey(rule), key -> new ArrayList<>()).add(rule);
        }

        List<Map<String, Object>> groups = new ArrayList<>();
        int identical = 0;
        int shadowed = 0;
        int sameResponse = 0;
        for (List<HttpMockRule> group : byIdentity.values()) {
            if (group.size() < 2) {
                continue;
            }
            List<Map<String, Object>> findings = new ArrayList<>();
            for (int i = 0; i < group.size(); i++) {
                for (int j = i + 1; j < group.size(); j++) {
                    HttpMockRule winner = group.get(i);
                    HttpMockRule target = group.get(j);
                    boolean identicalPair = conditionSignature(winner).equals(conditionSignature(target));
                    boolean shadowedPair = !identicalPair && covers(winner, target);
                    if (identicalPair) {
                        findings.add(finding(IDENTICAL, "warn", winner, target,
                                "两条启用规则的匹配条件完全相同，按优先级与创建顺序 #" + winner.getId()
                                        + " 总是先命中，#" + target.getId() + " 永远不会被选中",
                                "停用或删除 #" + target.getId() + "，或给它加上与 #" + winner.getId() + " 不同的匹配条件"));
                        identical++;
                    } else if (shadowedPair) {
                        findings.add(finding(SHADOWED, "warn", winner, target,
                                "#" + winner.getId() + " 没有额外的请求头 / 查询 / 请求体等条件且优先级更高，"
                                        + "满足 #" + target.getId() + " 的请求一定先被 #" + winner.getId() + " 命中",
                                "提高 #" + target.getId() + " 的优先级，或给 #" + winner.getId() + " 补上区分条件"));
                        shadowed++;
                    }
                    if (!identicalPair && !shadowedPair
                            && responseSignature(winner).equals(responseSignature(target))) {
                        findings.add(finding(SAME_RESPONSE, "info", winner, target,
                                "两条规则匹配条件不同，但响应配置完全相同（状态码、响应体、响应头、延迟、故障与序列）",
                                "确认两条是否应有不同响应；如果就是要分流到同一响应，可以合并匹配条件"));
                        sameResponse++;
                    }
                }
            }
            if (findings.isEmpty()) {
                continue;
            }
            Map<String, Object> groupView = new LinkedHashMap<>();
            HttpMockRule first = group.get(0);
            groupView.put("method", first.getMethod());
            groupView.put("path", first.getPath());
            String host = normalizeTargetHost(first.getTargetHost());
            groupView.put("targetHost", host.isEmpty() ? null : host);
            groupView.put("ruleCount", group.size());
            groupView.put("rules", group.stream().map(this::brief).toList());
            groupView.put("findings", findings);
            groups.add(groupView);
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("rules", rules.size());
        summary.put("active", active.size());
        summary.put("inactive", inactive);
        summary.put("groups", groups.size());
        summary.put("identical", identical);
        summary.put("shadowed", shadowed);
        summary.put("sameResponse", sameResponse);
        summary.put("findings", identical + shadowed + sameResponse);
        summary.put("clean", groups.isEmpty());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", now.toString());
        result.put("projectId", projectId);
        result.put("environment", environmentCode);
        result.put("summary", summary);
        result.put("groups", groups);
        return result;
    }

    private Map<String, Object> finding(String type, String level, HttpMockRule winner, HttpMockRule target,
                                        String reason, String suggestion) {
        Map<String, Object> finding = new LinkedHashMap<>();
        finding.put("type", type);
        finding.put("level", level);
        finding.put("winner", brief(winner));
        finding.put("target", brief(target));
        finding.put("reason", reason);
        finding.put("suggestion", suggestion);
        return finding;
    }

    private Map<String, Object> brief(HttpMockRule rule) {
        Map<String, Object> brief = new LinkedHashMap<>();
        brief.put("ruleId", rule.getId());
        brief.put("ruleName", rule.getName());
        brief.put("priority", rule.getPriority());
        brief.put("enabled", rule.isEnabled());
        brief.put("owner", rule.getOwner());
        brief.put("expiresAt", rule.getExpiresAt());
        brief.put("conditionSummary", conditionSummary(rule));
        brief.put("responseBrief", responseBrief(rule));
        return brief;
    }

    private String conditionSummary(HttpMockRule rule) {
        List<String> parts = new ArrayList<>();
        Map<String, String> headers = headerMap(rule.getMatchHeaders());
        if (!headers.isEmpty()) {
            parts.add("Header " + headers);
        }
        Map<String, String> query = queryMap(rule.getMatchQuery());
        if (!query.isEmpty()) {
            parts.add("Query " + query);
        }
        String bodyType = normalizedBodyType(rule);
        if (!"NONE".equals(bodyType)) {
            parts.add("Body " + bodyType + (isBlank(rule.getBodyMatchValue()) ? "" : "（有值）"));
        }
        int matchBody = arraySize(rule.getMatchBody());
        if (matchBody > 0) {
            parts.add("字段条件 " + matchBody + " 条");
        }
        int conditions = arraySize(rule.getMatchConditions());
        if (conditions > 0) {
            parts.add("条件表达式 " + conditions + " 条");
        }
        if (!isBlank(rule.getSourceIps())) {
            parts.add("来源 IP " + rule.getSourceIps().trim());
        }
        return parts.isEmpty() ? "无条件（同接口最宽）" : String.join(" · ", parts);
    }

    private String responseBrief(HttpMockRule rule) {
        String body = rule.getResponseBody() == null ? "" : rule.getResponseBody().trim();
        String bodyLabel = body.isEmpty() ? "空响应体" : (body.length() > 48 ? body.substring(0, 48) + "…" : body);
        String seq = rule.getResponseSequence() == null ? "" : " · 响应序列";
        return rule.getStatusCode() + " " + bodyLabel + seq;
    }

    private String identityKey(HttpMockRule rule) {
        return (rule.getMethod() == null ? "" : rule.getMethod().trim().toUpperCase(Locale.ROOT))
                + "|" + (rule.getPath() == null ? "" : rule.getPath().trim())
                + "|" + normalizeTargetHost(rule.getTargetHost());
    }

    private String normalizeTargetHost(String value) {
        if (value == null) {
            return "";
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        return trimmed;
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 匹配条件签名（不含优先级）：方法 / 路径 / 目标主机由同一分组保证，这里只比较条件。
     * 请求头名按小写比较，查询参数名区分大小写；JSON 树按字段排序后比较。
     */
    String conditionSignature(HttpMockRule rule) {
        Map<String, Object> signature = new TreeMap<>();
        signature.put("headers", headerMap(rule.getMatchHeaders()));
        signature.put("query", queryMap(rule.getMatchQuery()));
        signature.put("bodyType", normalizedBodyType(rule));
        signature.put("bodyValue", canonicalJson(rule.getBodyMatchValue()));
        signature.put("matchBody", canonicalJsonArray(rule.getMatchBody()));
        signature.put("matchConditions", canonicalJsonArray(rule.getMatchConditions()));
        signature.put("sourceIps", isBlank(rule.getSourceIps()) ? "" : rule.getSourceIps().trim());
        return write(signature);
    }

    /**
     * winner 的约束是否为 target 的子集（winner 更宽或相等），且 target 至少多一个约束。
     * 保守限制：winner 不能带任何请求体 / 字段条件 / 条件表达式 / 来源 IP 约束，避免算子语义误判。
     */
    boolean covers(HttpMockRule winner, HttpMockRule target) {
        if (!"NONE".equals(normalizedBodyType(winner))) {
            return false;
        }
        if (arraySize(winner.getMatchBody()) > 0 || arraySize(winner.getMatchConditions()) > 0) {
            return false;
        }
        if (!isBlank(winner.getSourceIps())) {
            return false;
        }
        Map<String, String> winnerHeaders = headerMap(winner.getMatchHeaders());
        Map<String, String> targetHeaders = headerMap(target.getMatchHeaders());
        if (!targetHeaders.entrySet().containsAll(winnerHeaders.entrySet())) {
            return false;
        }
        Map<String, String> winnerQuery = queryMap(winner.getMatchQuery());
        Map<String, String> targetQuery = queryMap(target.getMatchQuery());
        if (!targetQuery.entrySet().containsAll(winnerQuery.entrySet())) {
            return false;
        }
        // 必须至少多一个约束（相等的情形已经由 IDENTICAL 覆盖，这里再防一次）
        return constraintCount(target) > constraintCount(winner);
    }

    private int constraintCount(HttpMockRule rule) {
        int count = headerMap(rule.getMatchHeaders()).size() + queryMap(rule.getMatchQuery()).size();
        if (!"NONE".equals(normalizedBodyType(rule))) {
            count++;
        }
        if (arraySize(rule.getMatchBody()) > 0) {
            count++;
        }
        if (arraySize(rule.getMatchConditions()) > 0) {
            count++;
        }
        if (!isBlank(rule.getSourceIps())) {
            count++;
        }
        return count;
    }

    String responseSignature(HttpMockRule rule) {
        Map<String, Object> signature = new TreeMap<>();
        signature.put("statusCode", rule.getStatusCode());
        signature.put("contentType", rule.getContentType() == null ? "" : rule.getContentType().trim());
        signature.put("body", canonicalJson(rule.getResponseBody()));
        signature.put("headers", canonicalStringListMap(rule.getResponseHeaders()));
        signature.put("delayMs", rule.getDelayMs());
        signature.put("fault", canonicalTree(rule.getFaultInjection()));
        signature.put("sequence", canonicalTree(rule.getResponseSequence()));
        return write(signature);
    }

    private String normalizedBodyType(HttpMockRule rule) {
        String type = rule.getBodyMatchType();
        if (isBlank(type)) {
            return "NONE";
        }
        String upper = type.trim().toUpperCase(Locale.ROOT);
        if ("JSON".equals(upper) && isBlank(rule.getBodyMatchValue())) {
            return "NONE";
        }
        return upper;
    }

    private Map<String, String> headerMap(String json) {
        Map<String, String> result = new TreeMap<>();
        JsonNode node = readTree(json);
        if (node != null && node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
                String value = entry.getValue() == null || entry.getValue().isNull() ? "" : entry.getValue().asText().trim();
                if (!key.isEmpty()) {
                    result.put(key, value);
                }
            }
        }
        return result;
    }

    private Map<String, String> queryMap(String json) {
        Map<String, String> result = new TreeMap<>();
        JsonNode node = readTree(json);
        if (node != null && node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey() == null ? "" : entry.getKey().trim();
                String value = entry.getValue() == null || entry.getValue().isNull() ? "" : entry.getValue().asText().trim();
                if (!key.isEmpty()) {
                    result.put(key, value);
                }
            }
        }
        return result;
    }

    private Map<String, Object> canonicalStringListMap(Map<String, List<String>> map) {
        Map<String, Object> result = new TreeMap<>();
        if (map == null) {
            return result;
        }
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            List<String> values = new ArrayList<>();
            if (entry.getValue() != null) {
                for (String value : entry.getValue()) {
                    values.add(value == null ? "" : value.trim());
                }
            }
            result.put(key, values);
        }
        return result;
    }

    private int arraySize(String json) {
        JsonNode node = readTree(json);
        return node != null && node.isArray() ? node.size() : 0;
    }

    private JsonNode readTree(String json) {
        if (isBlank(json)) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception ex) {
            return null;
        }
    }

    private String canonicalJson(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        JsonNode node = readTree(trimmed);
        if (node == null) {
            return trimmed;
        }
        return canonicalNode(node).toString();
    }

    private String canonicalJsonArray(String json) {
        JsonNode node = readTree(json);
        if (node == null || !node.isArray()) {
            return "[]";
        }
        return canonicalNode(node).toString();
    }

    private String canonicalTree(Object value) {
        if (value == null) {
            return "";
        }
        try {
            return canonicalNode(objectMapper.valueToTree(value)).toString();
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }

    private JsonNode canonicalNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return objectMapper.nullNode();
        }
        if (node.isObject()) {
            ObjectNode sorted = objectMapper.createObjectNode();
            Map<String, JsonNode> fields = new TreeMap<>();
            Iterator<Map.Entry<String, JsonNode>> iterator = node.fields();
            while (iterator.hasNext()) {
                Map.Entry<String, JsonNode> entry = iterator.next();
                fields.put(entry.getKey(), entry.getValue());
            }
            for (Map.Entry<String, JsonNode> entry : fields.entrySet()) {
                sorted.set(entry.getKey(), canonicalNode(entry.getValue()));
            }
            return sorted;
        }
        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            for (JsonNode child : node) {
                array.add(canonicalNode(child));
            }
            return array;
        }
        return node;
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return String.valueOf(value);
        }
    }
}
