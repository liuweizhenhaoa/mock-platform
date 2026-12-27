package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 30-day recovery for deleted rules. Restore recreates a rule with a fresh id from the
 * credential-free snapshot; the original history is intentionally not resurrected.
 */
@Service
public class RuleRecycleService {

    private final RecycleBinItemRepository recycleRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final ObjectMapper objectMapper;

    public RuleRecycleService(RecycleBinItemRepository recycleRepository,
                              EnvironmentRepository environmentRepository,
                              HttpRuleService httpRuleService,
                              MethodRuleService methodRuleService,
                              MqService mqService,
                              ObjectMapper objectMapper) {
        this.recycleRepository = recycleRepository;
        this.environmentRepository = environmentRepository;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Long projectId) {
        Instant now = Instant.now();
        List<Map<String, Object>> items = new ArrayList<>();
        for (RecycleBinItem item : recycleRepository.findByProjectIdAndRestoredFalseOrderByDeletedAtDesc(projectId)) {
            if (item.getExpiresAt() != null && !item.getExpiresAt().isAfter(now)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", item.getId());
            entry.put("type", item.getResourceType());
            entry.put("resourceId", item.getResourceId());
            entry.put("name", item.getResourceName());
            entry.put("environmentId", item.getEnvironmentId());
            entry.put("environmentCode", environmentCode(item.getEnvironmentId()));
            entry.put("deletedBy", item.getDeletedBy());
            entry.put("deletedAt", item.getDeletedAt());
            entry.put("expiresAt", item.getExpiresAt());
            String source = item.getRuleSource();
            if (source == null || source.isBlank()) {
                source = AnnotationRuleService.SOURCE_MANUAL;
            }
            entry.put("source", source);
            entry.put("annotationKey", item.getAnnotationKey());
            entry.put("agentId", item.getAgentId());
            entry.put("remainingDays", Math.max(0,
                    Duration.between(now, item.getExpiresAt()).toDays()));
            entry.put("snapshot", item.getSnapshot());
            items.add(entry);
        }
        return items;
    }

    @Transactional
    public Map<String, Object> restore(Long projectId, Long itemId) {
        RecycleBinItem item = recycleRepository.findById(itemId)
                .filter(entry -> projectId.equals(entry.getProjectId()))
                .orElseThrow(() -> new NotFoundException("Recycle item " + itemId + " not found"));
        if (item.isRestored()) {
            throw new IllegalArgumentException("该回收站条目已恢复");
        }
        Long newRuleId;
        boolean restoredAsDisabled = false;
        try {
            switch (item.getResourceType()) {
                case HttpRuleService.RESOURCE_TYPE -> {
                    HttpRuleRequest snapshot = objectMapper.readValue(item.getSnapshot(), HttpRuleRequest.class);
                    HttpRuleRequest request = snapshot;
                    if (isExpired(snapshot.expiresAt())) {
                        request = withEnabled(snapshot, false);
                        restoredAsDisabled = true;
                    }
                    newRuleId = httpRuleService.restore(projectId, request, "恢复自回收站").getId();
                }
                case MethodRuleService.RESOURCE_TYPE -> {
                    MethodRuleRequest snapshot = objectMapper.readValue(item.getSnapshot(), MethodRuleRequest.class);
                    MethodRuleRequest request = snapshot;
                    if (isExpired(snapshot.expiresAt())) {
                        request = withEnabled(snapshot, false);
                        restoredAsDisabled = true;
                    }
                    newRuleId = methodRuleService.restore(projectId, request, item.getRuleSource(),
                            item.getAnnotationKey(), item.getAgentId(), item.getAnnotationConfirmed(),
                            "恢复自回收站").getId();
                }
                case MqService.RESOURCE_TYPE -> {
                    if (item.getContainerId() == null) {
                        throw new IllegalArgumentException("回收站条目缺少 MQ Topic，无法恢复");
                    }
                    MqRuleRequest snapshot = objectMapper.readValue(item.getSnapshot(), MqRuleRequest.class);
                    MqRuleRequest request = snapshot;
                    if (isExpired(snapshot.expiresAt())) {
                        request = withEnabled(snapshot, false);
                        restoredAsDisabled = true;
                    }
                    newRuleId = mqService.restoreRule(item.getContainerId(), request, "恢复自回收站").getId();
                }
                default -> throw new IllegalArgumentException("不支持的规则类型: " + item.getResourceType());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("回收站快照解析失败", e);
        }
        item.setRestored(true);
        item.setRestoredAt(Instant.now());
        recycleRepository.save(item);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", item.getResourceType());
        payload.put("restoredRuleId", newRuleId);
        payload.put("name", item.getResourceName());
        payload.put("source", item.getRuleSource());
        payload.put("restoredAsDisabled", restoredAsDisabled);
        payload.put("message", restoredAsDisabled
                ? "规则已过期，已恢复为停用状态，请延长有效期后手动启用" : null);
        return payload;
    }

    private boolean isExpired(Instant expiresAt) {
        return expiresAt != null && !expiresAt.isAfter(Instant.now());
    }

    /**
     * 只翻转 enabled，其余字段（含 matchBody / responseSequence / matchConditions /
     * faultInjection）原样保留——此前走 19 参构造器把这几类字段悄悄丢掉了，过期规则
     * 恢复后变成「条件没了、序列没了、故障也没了」的裸规则。
     */
    private HttpRuleRequest withEnabled(HttpRuleRequest request, boolean enabled) {
        return new HttpRuleRequest(request.name(), request.path(), request.method(),
                request.matchHeaders(), request.matchQuery(), request.bodyMatchType(),
                request.bodyMatchValue(), request.statusCode(), request.contentType(),
                request.responseBody(), request.responseHeaders(), request.delayMs(),
                request.priority(), enabled, request.environmentId(), request.expiresAt(),
                request.permanent(), request.sourceIps(), request.targetHost(),
                request.matchBody(), request.responseSequence(), request.matchConditions(),
                request.faultInjection());
    }

    private MethodRuleRequest withEnabled(MethodRuleRequest request, boolean enabled) {
        return new MethodRuleRequest(request.className(), request.methodName(),
                request.argMatchType(), request.argMatchValue(), request.returnJson(),
                request.priority(), enabled, request.environmentId(),
                request.confirmAnnotation(), request.expiresAt(), request.permanent(),
                request.targetIps(), request.targetAgentIds());
    }

    private MqRuleRequest withEnabled(MqRuleRequest request, boolean enabled) {
        return new MqRuleRequest(request.name(), request.matchType(), request.matchValue(),
                request.replyBody(), request.delayMs(), enabled, request.expiresAt(),
                request.permanent(), request.environmentId());
    }

    @Transactional
    public void purge(Long projectId, Long itemId) {
        RecycleBinItem item = recycleRepository.findById(itemId)
                .filter(entry -> projectId.equals(entry.getProjectId()))
                .orElseThrow(() -> new NotFoundException("Recycle item " + itemId + " not found"));
        recycleRepository.delete(item);
    }

    @Transactional
    public int purgeExpired() {
        List<RecycleBinItem> expired = recycleRepository.findByRestoredFalseAndExpiresAtBefore(Instant.now());
        if (!expired.isEmpty()) {
            recycleRepository.deleteAll(expired);
        }
        return expired.size();
    }

    private String environmentCode(Long environmentId) {
        if (environmentId == null) {
            return null;
        }
        return environmentRepository.findById(environmentId).map(Environment::getCode).orElse(null);
    }
}
