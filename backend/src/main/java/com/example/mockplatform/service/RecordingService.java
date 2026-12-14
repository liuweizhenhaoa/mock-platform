package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentRecordingItem;
import com.example.mockplatform.dto.AgentRecordingUpload;
import com.example.mockplatform.dto.GenerateRuleResult;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.RecordingSettingsView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MockRecording;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RecordingSettings;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MockRecordingRepository;
import com.example.mockplatform.repository.RecordingSettingsRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Stores opt-in outbound traffic captures and turns them into disabled HTTP rules. */
@Service
public class RecordingService {

    private static final int MAX_PATH = 1024;
    private static final int MAX_QUERY = 2048;
    private static final int MAX_BATCH = 100;
    private static final Set<String> SKIPPED_RESPONSE_HEADERS = Set.of(
            "content-length", "transfer-encoding", "connection", "keep-alive",
            "content-encoding", "set-cookie");

    private final MockRecordingRepository recordingRepository;
    private final RecordingSettingsRepository settingsRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final HttpRuleService httpRuleService;
    private final JsonSupport jsonSupport;

    private final int maxBodyBytes;
    private final int maxEntries;
    private final long retentionSeconds;

    public RecordingService(MockRecordingRepository recordingRepository,
                            RecordingSettingsRepository settingsRepository,
                            HttpMockRuleRepository ruleRepository,
                            HttpRuleService httpRuleService,
                            JsonSupport jsonSupport,
                            @Value("${mock.recording.max-body-bytes:262144}") int maxBodyBytes,
                            @Value("${mock.recording.max-entries:200}") int maxEntries,
                            @Value("${mock.recording.retention-seconds:3600}") long retentionSeconds) {
        this.recordingRepository = recordingRepository;
        this.settingsRepository = settingsRepository;
        this.ruleRepository = ruleRepository;
        this.httpRuleService = httpRuleService;
        this.jsonSupport = jsonSupport;
        this.maxBodyBytes = Math.max(1024, Math.min(1024 * 1024, maxBodyBytes));
        this.maxEntries = Math.max(1, Math.min(5000, maxEntries));
        this.retentionSeconds = Math.max(60, retentionSeconds);
    }

    public RecordingSettingsView settings(Project project, Environment environment) {
        boolean enabled = settingsRepository
                .findByProjectIdAndEnvironmentId(project.getId(), environment.getId())
                .map(RecordingSettings::isEnabled)
                .orElse(false);
        return new RecordingSettingsView(enabled, maxBodyBytes, maxEntries, retentionSeconds);
    }

    @Transactional
    public RecordingSettingsView updateSettings(Project project, Environment environment, boolean enabled) {
        RecordingSettings settings = settingsRepository
                .findByProjectIdAndEnvironmentId(project.getId(), environment.getId())
                .orElseGet(() -> {
                    RecordingSettings created = new RecordingSettings();
                    created.setProjectId(project.getId());
                    created.setEnvironmentId(environment.getId());
                    return created;
                });
        settings.setEnabled(enabled);
        settings.setUpdatedAt(Instant.now());
        settingsRepository.save(settings);
        return new RecordingSettingsView(enabled, maxBodyBytes, maxEntries, retentionSeconds);
    }

    /** Configuration sent back in the heartbeat response; production is always off. */
    public Map<String, Object> agentConfig(Project project, Environment environment) {
        boolean enabled = !environment.isProduction()
                && settings(project, environment).enabled();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("enabled", enabled);
        config.put("maxBodyBytes", maxBodyBytes);
        config.put("maxEntries", maxEntries);
        config.put("retentionSeconds", retentionSeconds);
        return config;
    }

    @Transactional
    public List<MockRecording> list(Project project, Environment environment) {
        Instant now = Instant.now();
        return recordingRepository
                .findByProjectIdAndEnvironmentIdOrderByRecordedAtDescIdDesc(
                        project.getId(), environment.getId())
                .stream()
                .filter(item -> item.getExpiresAt() == null || item.getExpiresAt().isAfter(now))
                .toList();
    }

    /** Stores one redacted batch, caps the environment at maxEntries and returns the new count. */
    @Transactional
    public Map<String, Object> ingest(Project project, Environment environment,
                                      AgentRecordingUpload upload) {
        List<AgentRecordingItem> items = upload.records() == null ? List.of() : upload.records();
        int stored = 0;
        Instant now = Instant.now();
        for (AgentRecordingItem item : items.stream().limit(MAX_BATCH).toList()) {
            MockRecording recording = toEntity(project, environment, upload.agentId(), item, now);
            if (recording == null) {
                continue;
            }
            recordingRepository.save(recording);
            stored++;
        }
        trim(project.getId(), environment.getId());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stored", stored);
        result.put("accepted", true);
        return result;
    }

    private MockRecording toEntity(Project project, Environment environment, String agentId,
                                   AgentRecordingItem item, Instant now) {
        if (item == null || item.path() == null || item.path().isBlank()) {
            return null;
        }
        String method = item.method() == null || item.method().isBlank()
                ? "GET" : item.method().trim().toUpperCase(Locale.ROOT);
        if (method.length() > 16) {
            method = method.substring(0, 16);
        }
        String contentType = trim(item.contentType(), 255);
        MockRecording recording = new MockRecording();
        recording.setProjectId(project.getId());
        recording.setEnvironmentId(environment.getId());
        recording.setAgentId(trim(agentId, 128));
        recording.setMethod(method);
        recording.setPath(trim(item.path(), MAX_PATH));
        recording.setQuery(truncateByChars(RecordingSanitizer.query(item.query()), MAX_QUERY));
        recording.setTargetHost(trim(item.targetHost(), 255));
        recording.setRequestHeaders(jsonSupport.write(RecordingSanitizer.headers(item.requestHeaders())));
        Body request = cap(RecordingSanitizer.body(item.requestBody(), requestContentType(item)),
                Boolean.TRUE.equals(item.requestSkipped()));
        recording.setRequestBody(request.text);
        recording.setRequestTruncated(Boolean.TRUE.equals(item.requestTruncated()) || request.truncated);
        recording.setRequestSkipped(request.skipped);
        Integer status = item.status();
        recording.setResponseStatus(status != null && status >= 100 && status <= 599 ? status : null);
        Map<String, List<String>> responseHeaders = RecordingSanitizer.headers(item.responseHeaders());
        responseHeaders.keySet().removeIf(name -> name != null
                && SKIPPED_RESPONSE_HEADERS.contains(name.toLowerCase(Locale.ROOT)));
        recording.setResponseHeaders(jsonSupport.write(responseHeaders));
        Body response = cap(RecordingSanitizer.body(item.responseBody(), contentType),
                Boolean.TRUE.equals(item.responseSkipped()));
        recording.setResponseBody(response.text);
        recording.setResponseTruncated(Boolean.TRUE.equals(item.responseTruncated()) || response.truncated);
        recording.setResponseSkipped(response.skipped);
        recording.setContentType(contentType);
        recording.setDurationMs(Math.max(0, item.durationMs() == null ? 0 : item.durationMs()));
        recording.setRecordedAt(parseInstant(item.recordedAt(), now));
        recording.setExpiresAt(Instant.now().plusSeconds(retentionSeconds));
        return recording;
    }

    private String requestContentType(AgentRecordingItem item) {
        Map<String, List<String>> headers = item.requestHeaders();
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null
                    && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private Body cap(String body, boolean skipped) {
        if (skipped) {
            return new Body(null, false, true);
        }
        if (body == null) {
            return new Body(null, false, false);
        }
        if (body.length() <= maxBodyBytes) {
            return new Body(body, false, false);
        }
        return new Body(body.substring(0, maxBodyBytes), true, false);
    }

    private void trim(Long projectId, Long environmentId) {
        long count = recordingRepository.countByProjectIdAndEnvironmentId(projectId, environmentId);
        if (count <= maxEntries) {
            return;
        }
        long surplus = count - maxEntries;
        List<MockRecording> oldest = recordingRepository
                .findByProjectIdAndEnvironmentIdOrderByRecordedAtAscIdAsc(projectId, environmentId);
        List<MockRecording> delete = new ArrayList<>();
        for (MockRecording item : oldest) {
            if (delete.size() >= surplus) {
                break;
            }
            delete.add(item);
        }
        recordingRepository.deleteAll(delete);
    }

    @Transactional
    public Map<String, Object> delete(Long recordingId) {
        MockRecording recording = recordingRepository.findById(recordingId)
                .orElseThrow(() -> new NotFoundException("Recording " + recordingId + " not found"));
        recordingRepository.delete(recording);
        return Map.of("deleted", recordingId);
    }

    @Transactional
    public Map<String, Object> clear(Long projectId, Long environmentId) {
        long before = recordingRepository.countByProjectIdAndEnvironmentId(projectId, environmentId);
        recordingRepository.deleteByProjectIdAndEnvironmentId(projectId, environmentId);
        return Map.of("deleted", before);
    }

    public MockRecording require(Long recordingId) {
        return recordingRepository.findById(recordingId)
                .orElseThrow(() -> new NotFoundException("Recording " + recordingId + " not found"));
    }

    /**
     * Creates a disabled rule from a recording. When a rule for the same method/path/target
     * already exists the caller gets a duplicate hint first; {@code allowDuplicate=true} creates
     * another disabled rule so the user can merge by hand.
     */
    public GenerateRuleResult generateRule(MockRecording recording, boolean allowDuplicate) {
        List<HttpMockRule> duplicates = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        recording.getProjectId(), recording.getEnvironmentId())
                .stream()
                .filter(rule -> rule.getMethod() != null
                        && rule.getMethod().equalsIgnoreCase(recording.getMethod()))
                .filter(rule -> rule.getPath() != null && rule.getPath().equals(recording.getPath()))
                .filter(rule -> java.util.Objects.equals(rule.getTargetHost(), recording.getTargetHost()))
                .toList();
        List<GenerateRuleResult.DuplicateRule> duplicateViews = duplicates.stream()
                .map(rule -> new GenerateRuleResult.DuplicateRule(rule.getId(), rule.getName(),
                        rule.isEnabled(), rule.getMethod(), rule.getPath(), rule.getTargetHost()))
                .toList();
        if (!duplicates.isEmpty() && !allowDuplicate) {
            return new GenerateRuleResult(false, true, null, null, duplicateViews,
                    "已存在同 method+path+目标服务的规则，可继续生成停用草稿或合并到现有规则");
        }

        String name = trim("录制 " + recording.getMethod() + " " + recording.getPath(), 128);
        Map<String, List<String>> responseHeaders = jsonSupport.readStringListMap(
                recording.getResponseHeaders());
        String responseContentType = recording.getContentType();
        if (responseContentType != null) {
            int semicolon = responseContentType.indexOf(';');
            responseContentType = trim((semicolon > 0
                    ? responseContentType.substring(0, semicolon)
                    : responseContentType).trim(), 128);
        }
        HttpRuleRequest request = new HttpRuleRequest(
                name, recording.getPath(), recording.getMethod(),
                null, null, "NONE", null,
                recording.getResponseStatus() == null ? 200 : recording.getResponseStatus(),
                responseContentType == null || responseContentType.isBlank()
                        ? "application/json" : responseContentType,
                recording.getResponseBody() == null ? "" : recording.getResponseBody(),
                responseHeaders, 0, 0,
                false, recording.getEnvironmentId(), null, true,
                null, recording.getTargetHost(), null, null);
        HttpMockRule rule = httpRuleService.create(recording.getProjectId(), request, true,
                "从录制生成（默认停用）");
        return new GenerateRuleResult(true, false, rule.getId(), rule.getName(), duplicateViews,
                "已生成停用规则，确认响应内容和目标服务后再启用");
    }

    @Scheduled(initialDelay = 120_000, fixedDelay = 300_000)
    @Transactional
    public void cleanupExpired() {
        recordingRepository.deleteByExpiresAtBefore(Instant.now());
    }

    private Instant parseInstant(String value, Instant fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            return fallback;
        }
    }

    private static String trim(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String truncateByChars(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private record Body(String text, boolean truncated, boolean skipped) {
    }
}
