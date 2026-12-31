package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 「流量 → HTTP 规则草稿」的共享转换内核（R24 录制批量转规则与 R27 HAR 导入共用）。
 *
 * <p>只做纯计算：脱敏（路径段泛化 + 响应体值级占位 + 敏感响应头丢弃）、Content-Type/路径规范性
 * 校验、冲突定位（method+path+targetHost）、覆盖合并与复杂规则（响应序列/故障注入）识别。
 * 写入与事务由调用方（{@link RecordingsToRulesService} / {@link HarImportService}）负责。</p>
 */
public final class TrafficRuleDraftSupport {

    static final List<String> BINARY_CONTENT_HINTS = List.of(
            "image/", "audio/", "video/", "application/pdf", "application/zip",
            "application/gzip", "application/octet-stream", "application/x-protobuf");

    private TrafficRuleDraftSupport() {
    }

    /** 一条待转换的流量样本（已从录制 / HAR 归一出来的最小字段集）。 */
    public record Source(Long sourceId, String method, String path, String targetHost, Integer status,
                         String contentType, String body, Map<String, List<String>> headers,
                         boolean responseSkipped, boolean responseTruncated) {
    }

    /** 转换结果：error 非空表示跳过；否则给出可直接落规则草稿的字段与脱敏明细。 */
    public record Conversion(String error, String errorCode, String name, String method, String path,
                             String targetHost, int statusCode, String contentType, String body,
                             Map<String, List<String>> responseHeaders,
                             List<SensitiveValueMasker.Masking> maskings) {

        public HttpRuleRequest toRequest(Long environmentId) {
            return new HttpRuleRequest(
                    name, path, method, null, null, "NONE", null,
                    statusCode, contentType, body, responseHeaders,
                    0, 0, false, environmentId, null, true, null, targetHost,
                    null, null, null, null);
        }
    }

    public static Conversion convert(Source source) {
        String method = source.method() == null || source.method().isBlank()
                ? "GET" : source.method().trim().toUpperCase(Locale.ROOT);
        String contentTypeRaw = source.contentType();
        String contentType = contentTypeRaw == null || contentTypeRaw.isBlank()
                ? "application/json" : contentTypeRaw;
        int semicolon = contentType.indexOf(';');
        if (semicolon > 0) {
            contentType = contentType.substring(0, semicolon).trim();
        }
        if (contentType.length() > 128) {
            contentType = contentType.substring(0, 128);
        }
        if (source.responseSkipped()) {
            return new Conversion("响应体未录制（二进制或超大被跳过），无法生成有效 mock 响应",
                    "RESPONSE_SKIPPED", null, null, null, null, 0, null, null, null, List.of());
        }
        String lowerType = contentType.toLowerCase(Locale.ROOT);
        for (String hint : BINARY_CONTENT_HINTS) {
            if (lowerType.contains(hint)) {
                return new Conversion("响应是二进制类型（" + contentType + "），不适合转成 mock 规则",
                        "RESPONSE_BINARY", null, null, null, null, 0, null, null, null, List.of());
            }
        }
        SensitiveValueMasker.Result pathResult = SensitiveValueMasker.maskPath(source.path());
        String path = pathResult.text() == null ? "" : pathResult.text().trim();
        if (path.isEmpty() || "/".equals(path)) {
            return new Conversion("录制路径为空或只到站点根，直接转成规则会吞掉整站请求，请手工创建",
                    "INVALID_PATH", null, null, null, null, 0, null, null, null, List.of());
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (path.length() > 512) {
            return new Conversion("录制路径超过 512 字符，无法作为规则路径",
                    "INVALID_PATH", null, null, null, null, 0, null, null, null, List.of());
        }
        SensitiveValueMasker.Result normalizedPath =
                new SensitiveValueMasker.Result(path, pathResult.maskings());
        SensitiveValueMasker.Result bodyResult = SensitiveValueMasker.maskBody(source.body());
        List<SensitiveValueMasker.Masking> maskings = new ArrayList<>(normalizedPath.maskings());
        maskings.addAll(bodyResult.maskings());
        List<SensitiveValueMasker.Masking> headerMaskings = new ArrayList<>();
        Map<String, List<String>> headers = SensitiveValueMasker.filterHeaders(
                source.headers(), headerMaskings);
        maskings.addAll(headerMaskings);
        String finalPath = normalizedPath.text();
        String name = trim("录制 " + method + " " + finalPath, 128);
        int status = source.status() == null ? 200 : source.status();
        return new Conversion(null, null, name, method, finalPath, source.targetHost(),
                status, contentType, bodyResult.text(), headers, List.copyOf(maskings));
    }

    /** overwrite 策略的响应合并：只替换状态码/Content-Type/响应体/响应头，其余保留。 */
    public static HttpRuleRequest mergeResponse(HttpRuleRequest snapshot, Conversion conversion) {
        return new HttpRuleRequest(
                snapshot.name(), snapshot.path(), snapshot.method(),
                snapshot.matchHeaders(), snapshot.matchQuery(),
                snapshot.bodyMatchType(), snapshot.bodyMatchValue(),
                conversion.statusCode(), conversion.contentType(), conversion.body(),
                conversion.responseHeaders(), snapshot.delayMs(), snapshot.priority(),
                snapshot.enabled(), snapshot.environmentId(), snapshot.expiresAt(),
                snapshot.permanent(), snapshot.sourceIps(), snapshot.targetHost(),
                snapshot.matchBody(), snapshot.responseSequence(),
                snapshot.matchConditions(), snapshot.faultInjection());
    }

    public static boolean isComplex(HttpMockRule rule) {
        boolean sequence = rule.getResponseSequence() != null && !rule.getResponseSequence().isEmpty();
        boolean fault = rule.getFaultInjection() != null
                && rule.getFaultInjection().mode() != null
                && !"none".equalsIgnoreCase(rule.getFaultInjection().mode());
        return sequence || fault;
    }

    public static HttpMockRule findConflict(List<HttpMockRule> rules, String method, String path,
                                            String targetHost) {
        String normalizedTarget = HttpRuleService.normalizeTargetHost(targetHost);
        for (HttpMockRule rule : rules) {
            if (rule.getMethod() != null && rule.getMethod().equalsIgnoreCase(method)
                    && Objects.equals(rule.getPath(), path)
                    && Objects.equals(rule.getTargetHost(), normalizedTarget)) {
                return rule;
            }
        }
        return null;
    }

    public static String identityKey(String method, String path, String targetHost) {
        return String.valueOf(method == null ? "GET" : method.toUpperCase(Locale.ROOT))
                + " " + path + " " + (targetHost == null ? "" : targetHost);
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
