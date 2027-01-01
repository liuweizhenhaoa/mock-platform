package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.dto.RecordingToMethodRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.ToRulesIdempotencyRecord;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MockRecordingRepository;
import com.example.mockplatform.repository.ToRulesIdempotencyRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 录制转方法级规则（R40）：把一条探针录制的响应体变成一条 JVM 方法级规则草稿。
 *
 * <p>与录制批量转 HTTP 规则（R24/R25）共用同一套守卫与幂等语义：
 * {@code ProductionGuard.requireMockAllowed} 让生产环境连预检都拒绝；预检零写入；
 * 提交单事务；可选幂等键复用 {@link ToRulesIdempotencyRepository}（同项目+环境+键唯一，
 * 同键同指纹回放快照，同键不同指纹 409）。与方法规则侧的差异：类名/方法名/参数匹配由用户
 * 在向导里指定（录制只有 HTTP 语义，无法推断 JVM 调用点），响应体取自录制；录制入库时已
 * 按字段名脱敏，敏感值不会经此通道进入规则存储。生成的规则 {@code source=RECORDING}、
 * 默认停用、{@code validationStatus=UNVERIFIED}，由探针在线校验类/方法是否存在。</p>
 */
@Service
public class RecordingToMethodRuleService {

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final int PREVIEW_CHARS = 2000;

    private final MockRecordingRepository recordingRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MethodRuleService methodRuleService;
    private final ToRulesIdempotencyRepository idempotencyRepository;
    private final JsonSupport jsonSupport;
    private final TransactionTemplate transaction;

    public RecordingToMethodRuleService(MockRecordingRepository recordingRepository,
                                        MethodMockRuleRepository methodRuleRepository,
                                        MethodRuleService methodRuleService,
                                        ToRulesIdempotencyRepository idempotencyRepository,
                                        JsonSupport jsonSupport,
                                        PlatformTransactionManager transactionManager) {
        this.recordingRepository = recordingRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.methodRuleService = methodRuleService;
        this.idempotencyRepository = idempotencyRepository;
        this.jsonSupport = jsonSupport;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ public API

    /** 预检：校验录制归属与响应体可用性，返回草稿内容与冲突提示，永不写入。 */
    public Map<String, Object> preview(Long projectId, Environment environment,
                                       Long recordingId, RecordingToMethodRuleRequest request) {
        ProductionGuard.requireMockAllowed(environment, "录制转方法规则");
        MockRecording recording = requireRecording(projectId, environment, recordingId);
        String returnJson = requireReturnJson(recording);
        MethodMockRule existing = findConflict(projectId, environment.getId(), request);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dryRun", true);
        body.put("environmentId", environment.getId());
        body.put("environmentCode", environment.getCode());
        body.put("recording", recordingView(recording));
        body.put("draft", draftView(request, returnJson));
        body.put("conflict", conflictView(existing));
        body.put("message", existing != null
                ? "同环境已存在同目标的「" + existing.getClassName() + "#" + existing.getMethodName()
                  + "」方法规则（ruleId " + existing.getId() + "）；提交时若该规则创建者与当前用户不同将被拒绝"
                : "草稿可用：将生成 source=RECORDING 的停用方法规则，响应体取自该录制");
        return body;
    }

    /** 提交：单事务创建停用草稿；可选幂等键与录制批量转规则（R25）同语义。 */
    public Map<String, Object> commit(Long projectId, Environment environment,
                                      Long recordingId, RecordingToMethodRuleRequest request) {
        ProductionGuard.requireMockAllowed(environment, "录制转方法规则");
        MockRecording recording = requireRecording(projectId, environment, recordingId);
        String returnJson = requireReturnJson(recording);
        String key = normalizeIdempotencyKey(request.idempotencyKey());
        String fingerprint = key == null ? null
                : fingerprint(projectId, environment.getId(), recordingId, request);
        if (key != null) {
            Optional<ToRulesIdempotencyRecord> existing = idempotencyRepository
                    .findByProjectIdAndEnvironmentIdAndIdemKey(projectId, environment.getId(), key);
            if (existing.isPresent()) {
                return replay(existing.get(), fingerprint, key);
            }
        }
        Map<String, Object> body;
        try {
            body = transaction.execute(status -> {
                MethodRuleRequestAdapter adapter = MethodRuleRequestAdapter.of(request, returnJson);
                MethodMockRule rule = methodRuleService.createImported(projectId, adapter.request(),
                        false, "录制转方法规则（录制 " + recordingId + "，默认停用）",
                        new MethodRuleService.RuleOrigin(MethodRuleService.SOURCE_RECORDING,
                                recording.getAgentId(), adapter.paramTypes(), null, null,
                                null, true, false, null, null, null));
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("ruleId", rule.getId());
                out.put("className", rule.getClassName());
                out.put("methodName", rule.getMethodName());
                out.put("argMatchType", rule.getArgMatchType());
                out.put("argMatchValue", rule.getArgMatchValue());
                out.put("paramTypes", rule.getParamTypes());
                out.put("priority", rule.getPriority());
                out.put("enabled", rule.isEnabled());
                out.put("validationStatus", rule.getValidationStatus());
                out.put("source", rule.getSource());
                out.put("returnJsonChars", returnJson.length());
                out.put("message", "已生成方法规则草稿（默认停用），等待探针校验类/方法存在后启用");
                if (key != null) {
                    out.put("idempotencyKey", key);
                    out.put("idempotentReplay", false);
                    ToRulesIdempotencyRecord record = new ToRulesIdempotencyRecord();
                    record.setProjectId(projectId);
                    record.setEnvironmentId(environment.getId());
                    record.setIdemKey(key);
                    record.setFingerprint(fingerprint);
                    record.setResponseJson(jsonSupport.write(out));
                    record.setCreatedAt(Instant.now());
                    idempotencyRepository.saveAndFlush(record);
                }
                return out;
            });
        } catch (DataIntegrityViolationException race) {
            // 并发同键：另一个事务先落库，这里整体回滚后按快照回放（或指纹冲突 409）。
            if (key != null) {
                Optional<ToRulesIdempotencyRecord> existing = idempotencyRepository
                        .findByProjectIdAndEnvironmentIdAndIdemKey(projectId, environment.getId(), key);
                if (existing.isPresent()) {
                    return replay(existing.get(), fingerprint, key);
                }
            }
            throw race;
        }
        return body == null ? Map.of() : body;
    }

    // ------------------------------------------------------------------ internals

    private MockRecording requireRecording(Long projectId, Environment environment, Long recordingId) {
        MockRecording recording = recordingRepository.findById(recordingId)
                .orElseThrow(() -> new IllegalArgumentException("录制 " + recordingId + " 不存在"));
        if (!Objects.equals(recording.getProjectId(), projectId)
                || !Objects.equals(recording.getEnvironmentId(), environment.getId())) {
            throw new IllegalArgumentException(
                    "录制 " + recordingId + " 不属于项目 " + projectId + " 的环境 " + environment.getCode());
        }
        return recording;
    }

    private String requireReturnJson(MockRecording recording) {
        if (recording.isResponseSkipped() || recording.getResponseBody() == null
                || recording.getResponseBody().isBlank()) {
            throw new IllegalArgumentException(
                    "录制 " + recording.getId() + " 没有可用响应体（responseSkipped 或为空），无法转为方法规则");
        }
        String body = recording.getResponseBody();
        try {
            jsonSupport.requireValidJson(body, "returnJson");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    "录制响应体不是合法 JSON，方法规则要求 returnJson 为合法 JSON：" + e.getMessage());
        }
        return body;
    }

    private MethodMockRule findConflict(Long projectId, Long environmentId,
                                        RecordingToMethodRuleRequest request) {
        String className = request.className().trim();
        String methodName = request.methodName().trim();
        String matchType = request.argMatchType().trim().toUpperCase(Locale.ROOT);
        String matchValue = "NONE".equals(matchType) ? null
                : (request.argMatchValue() == null ? null : request.argMatchValue().trim());
        return methodRuleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId)
                .stream()
                .filter(rule -> className.equalsIgnoreCase(rule.getClassName())
                        && methodName.equalsIgnoreCase(rule.getMethodName())
                        && matchType.equalsIgnoreCase(rule.getArgMatchType())
                        && Objects.equals(normalize(matchValue), normalize(rule.getArgMatchValue())))
                .findFirst()
                .orElse(null);
    }

    private static String normalize(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private Map<String, Object> recordingView(MockRecording recording) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", recording.getId());
        view.put("method", recording.getMethod());
        view.put("path", recording.getPath());
        view.put("targetHost", recording.getTargetHost());
        view.put("responseStatus", recording.getResponseStatus());
        view.put("contentType", recording.getContentType());
        view.put("responseChars", recording.getResponseBody() == null ? 0 : recording.getResponseBody().length());
        view.put("recordedAt", recording.getRecordedAt());
        view.put("agentId", recording.getAgentId());
        return view;
    }

    private Map<String, Object> draftView(RecordingToMethodRuleRequest request, String returnJson) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("className", request.className().trim());
        view.put("methodName", request.methodName().trim());
        view.put("argMatchType", request.argMatchType().trim().toUpperCase(Locale.ROOT));
        view.put("argMatchValue", "NONE".equals(request.argMatchType().trim().toUpperCase(Locale.ROOT))
                ? null : request.argMatchValue());
        view.put("paramTypes", blankToNull(request.paramTypes()));
        view.put("priority", request.priority() == null ? 0 : request.priority());
        view.put("source", MethodRuleService.SOURCE_RECORDING);
        view.put("enabled", false);
        view.put("returnJsonChars", returnJson.length());
        view.put("returnJsonPreview", returnJson.length() <= PREVIEW_CHARS
                ? returnJson : returnJson.substring(0, PREVIEW_CHARS) + "…");
        return view;
    }

    private Map<String, Object> conflictView(MethodMockRule existing) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("conflict", existing != null);
        if (existing != null) {
            view.put("existingRuleId", existing.getId());
            view.put("existingRuleName", existing.getClassName() + "#" + existing.getMethodName());
        }
        return view;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (!IDEMPOTENCY_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("idempotencyKey 只允许 1–128 位字母、数字与 . _ : - 字符");
        }
        return key;
    }

    private static String fingerprint(Long projectId, Long environmentId, Long recordingId,
                                      RecordingToMethodRuleRequest request) {
        StringBuilder canonical = new StringBuilder();
        canonical.append("kind=method-rule").append('\n');
        canonical.append("project=").append(projectId).append('\n');
        canonical.append("env=").append(environmentId).append('\n');
        canonical.append("recording=").append(recordingId).append('\n');
        canonical.append("class=").append(request.className().trim()).append('\n');
        canonical.append("method=").append(request.methodName().trim()).append('\n');
        canonical.append("argMatchType=")
                .append(request.argMatchType().trim().toUpperCase(Locale.ROOT)).append('\n');
        canonical.append("argMatchValue=")
                .append(request.argMatchValue() == null ? "" : request.argMatchValue().trim()).append('\n');
        canonical.append("paramTypes=")
                .append(request.paramTypes() == null ? "" : request.paramTypes().trim()).append('\n');
        canonical.append("priority=").append(request.priority() == null ? 0 : request.priority()).append('\n');
        return sha256Hex(canonical.toString());
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private Map<String, Object> replay(ToRulesIdempotencyRecord record, String fingerprint, String key) {
        if (!record.getFingerprint().equals(fingerprint)) {
            throw new ConflictException(
                    "幂等键「" + key + "」已用于另一次不同的录制转方法规则请求（录制或目标不同），请更换幂等键后重试",
                    List.of(Map.of("idempotencyKey", key)));
        }
        Map<String, Object> stored = jsonSupport.read(record.getResponseJson(), new TypeReference<>() {
        });
        Map<String, Object> body = new LinkedHashMap<>(stored);
        body.put("idempotencyKey", key);
        body.put("idempotentReplay", true);
        body.put("message", "幂等命中：该幂等键的提交已完成，已回放上次结果，未重复生成规则");
        return body;
    }

    /**
     * 把录制转方法规则请求适配成 {@link com.example.mockplatform.dto.MethodRuleRequest}：
     * 环境取请求里的 environmentId，响应体取录制；enabled=false 生成停用草稿。
     */
    record MethodRuleRequestAdapter(com.example.mockplatform.dto.MethodRuleRequest request, String paramTypes) {
        static MethodRuleRequestAdapter of(RecordingToMethodRuleRequest source, String returnJson) {
            String paramTypes = source.paramTypes() == null || source.paramTypes().isBlank()
                    ? null : source.paramTypes().trim();
            return new MethodRuleRequestAdapter(new com.example.mockplatform.dto.MethodRuleRequest(
                    source.className().trim(), source.methodName().trim(),
                    source.argMatchType().trim().toUpperCase(Locale.ROOT),
                    "NONE".equals(source.argMatchType().trim().toUpperCase(Locale.ROOT))
                            ? null : source.argMatchValue(),
                    returnJson,
                    source.priority() == null ? 0 : source.priority(),
                    false,
                    source.environmentId(),
                    true,
                    null,
                    true,
                    null,
                    null), paramTypes);
        }
    }
}
