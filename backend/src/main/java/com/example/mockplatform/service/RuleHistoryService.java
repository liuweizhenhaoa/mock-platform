package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.RuleVersion;
import com.example.mockplatform.repository.RuleVersionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read and rollback entry points for rule version history. Rollback is applied through the normal
 * update path with conflict checks skipped, and the update records a brand-new version.
 */
@Service
public class RuleHistoryService {

    private final RuleVersionRepository versionRepository;
    private final RuleVersionService versionService;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final ActivityService activityService;
    private final ObjectMapper objectMapper;

    public RuleHistoryService(RuleVersionRepository versionRepository,
                              RuleVersionService versionService,
                              HttpRuleService httpRuleService,
                              MethodRuleService methodRuleService,
                              MqService mqService,
                              ActivityService activityService,
                              ObjectMapper objectMapper) {
        this.versionRepository = versionRepository;
        this.versionService = versionService;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.activityService = activityService;
        this.objectMapper = objectMapper;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(Long projectId, String resourceType, Long resourceId) {
        String type = normalizeType(resourceType);
        return versionRepository
                .findByResourceTypeAndResourceIdOrderByVersionNumberDesc(type, resourceId)
                .stream()
                .filter(version -> projectId.equals(version.getProjectId()))
                .map(this::metadata)
                .toList();
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(Long projectId, String resourceType, Long resourceId, Long versionId) {
        RuleVersion version = requireVersion(projectId, resourceType, resourceId, versionId);
        Map<String, Object> payload = metadata(version);
        payload.put("snapshot", versionService.readSnapshot(version));
        return payload;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> diff(Long projectId, String resourceType, Long resourceId, Long versionId,
                                    Long againstId) {
        RuleVersion version = requireVersion(projectId, resourceType, resourceId, versionId);
        RuleVersion against;
        if (againstId != null) {
            against = requireVersion(projectId, resourceType, resourceId, againstId);
        } else {
            against = versionRepository
                    .findFirstByResourceTypeAndResourceIdAndVersionNumberLessThanOrderByVersionNumberDesc(
                            version.getResourceType(), version.getResourceId(), version.getVersionNumber())
                    .orElse(null);
        }
        JsonNode before = against == null ? null : versionService.readSnapshot(against);
        JsonNode after = versionService.readSnapshot(version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("version", metadata(version));
        payload.put("against", against == null ? null : metadata(against));
        payload.put("changes", versionService.diff(before, after));
        return payload;
    }

    @Transactional
    public Map<String, Object> rollback(Long projectId, String resourceType, Long resourceId, Long versionId) {
        RuleVersion version = requireVersion(projectId, resourceType, resourceId, versionId);
        JsonNode snapshot = versionService.readSnapshot(version);
        String summary = "回滚到版本 v" + version.getVersionNumber();
        Long ruleId;
        Long environmentId = null;
        String ruleName = null;
        try {
            switch (version.getResourceType()) {
                case HttpRuleService.RESOURCE_TYPE -> {
                    HttpRuleRequest request = objectMapper.treeToValue(snapshot, HttpRuleRequest.class);
                    HttpMockRule saved = httpRuleService.update(version.getResourceId(), request, true, summary);
                    ruleId = saved.getId();
                    ruleName = saved.getName();
                    environmentId = saved.getEnvironmentId();
                }
                case MethodRuleService.RESOURCE_TYPE -> {
                    MethodRuleRequest request = objectMapper.treeToValue(snapshot, MethodRuleRequest.class);
                    MethodMockRule saved = methodRuleService.update(
                            version.getResourceId(), request, true, summary);
                    ruleId = saved.getId();
                    ruleName = saved.getClassName() + "#" + saved.getMethodName();
                    environmentId = saved.getEnvironmentId();
                }
                case MqService.RESOURCE_TYPE -> {
                    MqRuleRequest request = objectMapper.treeToValue(snapshot, MqRuleRequest.class);
                    MqRule saved = mqService.updateRule(version.getResourceId(), request, summary);
                    ruleId = saved.getId();
                    ruleName = saved.getName();
                    environmentId = saved.getEnvironmentId();
                }
                default -> throw new IllegalArgumentException("不支持的规则类型: " + version.getResourceType());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("版本快照解析失败", e);
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("rolledBackTo", version.getVersionNumber());
        detail.put("versionId", version.getId());
        activityService.record(projectId, environmentId, ActivityService.ACTION_ROLLED_BACK,
                version.getResourceType(), ruleId, ruleName, summary, detail);
        RuleVersion latest = versionRepository
                .findFirstByResourceTypeAndResourceIdOrderByVersionNumberDesc(
                        version.getResourceType(), ruleId)
                .orElse(version);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ruleId", ruleId);
        payload.put("rolledBackTo", version.getVersionNumber());
        payload.put("newVersion", metadata(latest));
        return payload;
    }

    private RuleVersion requireVersion(Long projectId, String resourceType, Long resourceId, Long versionId) {
        String type = normalizeType(resourceType);
        RuleVersion version = versionRepository.findById(versionId)
                .orElseThrow(() -> new NotFoundException("Rule version " + versionId + " not found"));
        if (!projectId.equals(version.getProjectId()) || !type.equals(version.getResourceType())
                || !resourceId.equals(version.getResourceId())) {
            throw new NotFoundException("Rule version " + versionId + " not found");
        }
        return version;
    }

    private Map<String, Object> metadata(RuleVersion version) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", version.getId());
        entry.put("versionNumber", version.getVersionNumber());
        entry.put("summary", version.getSummary());
        entry.put("actor", version.getActor());
        entry.put("createdAt", version.getCreatedAt() == null ? Instant.now() : version.getCreatedAt());
        return entry;
    }

    private String normalizeType(String resourceType) {
        if (resourceType == null) {
            throw new IllegalArgumentException("Unsupported rule type: null");
        }
        String type = resourceType.trim().toUpperCase();
        // Short aliases keep URLs readable; stored resource types stay canonical.
        switch (type) {
            case "HTTP" -> type = HttpRuleService.RESOURCE_TYPE;
            case "METHOD" -> type = MethodRuleService.RESOURCE_TYPE;
            case "MQ" -> type = MqService.RESOURCE_TYPE;
            default -> { }
        }
        if (!type.equals(HttpRuleService.RESOURCE_TYPE) && !type.equals(MethodRuleService.RESOURCE_TYPE)
                && !type.equals(MqService.RESOURCE_TYPE)) {
            throw new IllegalArgumentException("Unsupported rule type: " + resourceType);
        }
        return type;
    }
}
