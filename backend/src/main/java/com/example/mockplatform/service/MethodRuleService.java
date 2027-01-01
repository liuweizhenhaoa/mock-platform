package com.example.mockplatform.service;

import com.example.mockplatform.common.ConflictException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.AgentRule;
import com.example.mockplatform.dto.MethodRuleCloneRequest;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.RecycleBinItem;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.repository.RecycleBinItemRepository;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@Service
public class MethodRuleService {

    public static final String RESOURCE_TYPE = "METHOD_RULE";
    public static final String SOURCE_RECORDING = "RECORDING";
    private static final long DEFAULT_TTL_SECONDS = 24L * 3600;

    private final MethodMockRuleRepository ruleRepository;
    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;
    private final RuleVersionService versionService;
    private final RecycleBinItemRepository recycleRepository;

    public MethodRuleService(MethodMockRuleRepository ruleRepository,
                             ProjectRepository projectRepository,
                             ProjectService projectService,
                             JsonSupport jsonSupport,
                             ActivityService activityService,
                             RuleVersionService versionService,
                             RecycleBinItemRepository recycleRepository) {
        this.ruleRepository = ruleRepository;
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
        this.versionService = versionService;
        this.recycleRepository = recycleRepository;
    }

    @Transactional(readOnly = true)
    public List<MethodMockRule> list(Long projectId, String environmentCode) {
        projectService.get(projectId);
        if (environmentCode == null || environmentCode.isBlank()) {
            return ruleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId);
        }
        Long environmentId = projectService.resolveEnvironment(projectId, environmentCode).getId();
        return ruleRepository.findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId);
    }

    @Transactional
    public MethodMockRule create(Long projectId, MethodRuleRequest request) {
        return create(projectId, request, false, null);
    }

    @Transactional
    public MethodMockRule create(Long projectId, MethodRuleRequest request, boolean skipConflict, String summary) {
        projectService.get(projectId);
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        rule.setSource(AnnotationRuleService.SOURCE_MANUAL);
        rule.setAnnotationConfirmed(true);
        apply(rule, projectId, request, null);
        if (!skipConflict) {
            requireNoConflict(rule, null);
        }
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_CREATED, summary, null);
        return rule;
    }

    /**
     * Annotation provenance carried by portable imports/clones. Optional fields stay null for
     * legacy packs so their existing import semantics are unchanged.
     */
    public record RuleOrigin(String source, String agentId, String paramTypes,
                             String methodSignature, String returnType, String annotationState,
                             Boolean annotationConfirmed, Boolean annotationValueProvided,
                             String annotationKey, Instant lastReportedAt, Instant orphanedAt) {
    }

    @Transactional
    public MethodMockRule createImported(Long projectId, MethodRuleRequest request,
                                         boolean skipConflict, String summary, RuleOrigin origin) {
        projectService.get(projectId);
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        if (origin == null) {
            rule.setSource(AnnotationRuleService.SOURCE_MANUAL);
            rule.setAnnotationConfirmed(true);
        } else {
            applyOrigin(rule, origin);
        }
        apply(rule, projectId, request, null);
        refreshImportedAnnotationKey(rule);
        if (!skipConflict) {
            requireNoConflict(rule, null);
        }
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_CREATED, summary, null);
        return rule;
    }

    @Transactional
    public MethodMockRule updateImported(Long ruleId, MethodRuleRequest request,
                                         boolean skipConflict, String summary, RuleOrigin origin) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        if (origin != null) {
            applyOrigin(rule, origin);
        }
        apply(rule, rule.getProjectId(), request, rule.getEnvironmentId());
        refreshImportedAnnotationKey(rule);
        if (!skipConflict) {
            requireNoConflict(rule, ruleId);
        }
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_UPDATED, summary, null);
        return rule;
    }

    private void applyOrigin(MethodMockRule rule, RuleOrigin origin) {
        boolean annotation = AnnotationRuleService.SOURCE_ANNOTATION.equals(origin.source());
        rule.setSource(annotation ? AnnotationRuleService.SOURCE_ANNOTATION
                : SOURCE_RECORDING.equals(origin.source()) ? SOURCE_RECORDING
                : AnnotationRuleService.SOURCE_MANUAL);
        rule.setAgentId(blankToNull(origin.agentId()));
        rule.setParamTypes(blankToNull(origin.paramTypes()));
        rule.setMethodSignature(blankToNull(origin.methodSignature()));
        rule.setReturnType(blankToNull(origin.returnType()));
        rule.setAnnotationState(blankToNull(origin.annotationState()));
        rule.setAnnotationConfirmed(origin.annotationConfirmed() == null
                ? !annotation : origin.annotationConfirmed());
        rule.setAnnotationValueProvided(origin.annotationValueProvided());
        rule.setAnnotationKey(null);
        rule.setLastReportedAt(origin.lastReportedAt());
        rule.setOrphanedAt(origin.orphanedAt());
    }

    /**
     * annotationKey embeds projectId/environmentId and has a global unique index, so an imported
     * rule must be rebound to the target project/environment instead of copying the source key.
     */
    private void refreshImportedAnnotationKey(MethodMockRule rule) {
        if (rule.getAgentId() == null || rule.getEnvironmentId() == null) {
            return;
        }
        String signature = rule.getMethodSignature();
        if (signature == null || signature.isBlank()) {
            signature = rule.getClassName() + "#" + rule.getMethodName() + "("
                    + (rule.getParamTypes() == null ? "" : rule.getParamTypes()) + ")";
        }
        rule.setAnnotationKey(AnnotationRuleService.annotationKey(rule.getAgentId(),
                rule.getProjectId(), rule.getEnvironmentId(), signature));
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * Recreates a deleted method rule from its recycle snapshot as RESTORED. Annotation
     * provenance is carried over so a restored annotation rule is not treated as MANUAL.
     */
    @Transactional
    public MethodMockRule restore(Long projectId, MethodRuleRequest request, String source,
                                  String annotationKey, String agentId, Boolean annotationConfirmed,
                                  String summary) {
        projectService.get(projectId);
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        boolean annotation = AnnotationRuleService.SOURCE_ANNOTATION.equals(source);
        rule.setSource(annotation ? AnnotationRuleService.SOURCE_ANNOTATION
                : AnnotationRuleService.SOURCE_MANUAL);
        rule.setAnnotationConfirmed(annotation
                ? !Boolean.FALSE.equals(annotationConfirmed) : true);
        if (annotation) {
            rule.setAnnotationKey(annotationKey);
            rule.setAgentId(agentId);
        }
        apply(rule, projectId, request, null);
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_RESTORED, summary, null);
        return rule;
    }

    /**
     * Copies a method rule into the same or another environment. The copy is disabled by default,
     * is always recorded as a MANUAL rule (annotation provenance stays with the source), and keeps
     * the concrete parameter types so overload matching does not widen accidentally.
     */
    @Transactional
    public MethodMockRule clone(Long ruleId, MethodRuleCloneRequest request) {
        MethodMockRule source = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        Long environmentId = request.environmentId() == null
                ? source.getEnvironmentId()
                : projectService.requireProjectEnvironment(source.getProjectId(), request.environmentId()).getId();
        Environment targetEnvironment = projectService.requireProjectEnvironment(source.getProjectId(),
                environmentId);
        boolean enabled = request.enabled() != null && request.enabled();
        if (targetEnvironment.isProduction()) {
            enabled = false;
        }
        Instant now = Instant.now();
        Instant expiresAt = source.getExpiresAt();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            expiresAt = now.plusSeconds(DEFAULT_TTL_SECONDS);
        }
        MethodRuleRequest copy = new MethodRuleRequest(source.getClassName(), source.getMethodName(),
                source.getArgMatchType(), source.getArgMatchValue(), source.getReturnJson(),
                source.getPriority(), enabled, environmentId, false, expiresAt, expiresAt == null,
                source.getTargetIps(), source.getTargetAgentIds());
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(source.getProjectId());
        rule.setSource(AnnotationRuleService.SOURCE_MANUAL);
        rule.setAnnotationConfirmed(true);
        // Not an annotation rule any more, but the overload identity must survive the copy.
        rule.setParamTypes(source.getParamTypes());
        rule.setMethodSignature(source.getMethodSignature());
        apply(rule, source.getProjectId(), copy, null);
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_CREATED,
                "复制方法规则「" + displayName(source) + "」", null);
        return rule;
    }

    @Transactional
    public MethodMockRule update(Long ruleId, MethodRuleRequest request) {
        return update(ruleId, request, false, null);
    }

    @Transactional
    public MethodMockRule update(Long ruleId, MethodRuleRequest request, boolean skipConflict, String summary) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        apply(rule, rule.getProjectId(), request, rule.getEnvironmentId());
        if (!skipConflict) {
            requireNoConflict(rule, ruleId);
        }
        ruleRepository.save(rule);
        recordChange(rule, ActivityService.ACTION_UPDATED, summary, null);
        return rule;
    }

    /**
     * Quick enable/disable from logs or the active panel. Annotation drafts keep their existing
     * safety guards; configuration is otherwise untouched.
     */
    @Transactional
    public MethodMockRule setState(Long ruleId, boolean enabled, Instant expiresAt, String summary) {
        return setStateInternal(ruleId, enabled, expiresAt,
                enabled ? ActivityService.ACTION_ENABLED : ActivityService.ACTION_DISABLED, summary);
    }

    @Transactional
    public MethodMockRule expire(Long ruleId) {
        return setStateInternal(ruleId, false, null, ActivityService.ACTION_EXPIRED, "到期自动停用");
    }

    private MethodMockRule setStateInternal(Long ruleId, boolean enabled, Instant expiresAt,
                                            String action, String summary) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        requireAnnotationEnableAllowed(rule, enabled);
        if (enabled) {
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(rule.getProjectId(), rule.getEnvironmentId()));
        }
        boolean wasEnabled = rule.isEnabled();
        Instant previousExpiry = rule.getExpiresAt();
        rule.setEnabled(enabled);
        if (!ActivityService.ACTION_EXPIRED.equals(action)) {
            rule.setExpiresAt(expiresAt);
        }
        ruleRepository.save(rule);
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("previousEnabled", wasEnabled);
        extra.put("previousExpiresAt", previousExpiry == null ? null : previousExpiry.toString());
        recordChange(rule, action, summary, extra);
        return rule;
    }

    @Transactional
    public Long delete(Long ruleId) {
        MethodMockRule rule = ruleRepository.findById(ruleId)
                .orElseThrow(() -> new NotFoundException("Method rule " + ruleId + " not found"));
        RecycleBinItem item = new RecycleBinItem();
        item.setProjectId(rule.getProjectId());
        item.setEnvironmentId(rule.getEnvironmentId());
        item.setResourceType(RESOURCE_TYPE);
        item.setResourceId(rule.getId());
        item.setResourceName(displayName(rule));
        item.setSnapshot(versionService.snapshotJson(toRequest(rule)));
        item.setRuleSource(rule.getSource());
        item.setAnnotationKey(rule.getAnnotationKey());
        item.setAgentId(rule.getAgentId());
        item.setAnnotationConfirmed(rule.getAnnotationConfirmed());
        item.setDeletedBy(AuditSupport.currentActor());
        recycleRepository.save(item);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("className", rule.getClassName());
        detail.put("methodName", rule.getMethodName());
        detail.put("recycleItemId", item.getId());
        activityService.record(rule.getProjectId(), rule.getEnvironmentId(), ActivityService.ACTION_DELETED,
                RESOURCE_TYPE, rule.getId(), displayName(rule),
                "删除方法规则「" + displayName(rule) + "」", detail);
        ruleRepository.delete(rule);
        return item.getId();
    }

    public MethodRuleRequest snapshotOf(MethodMockRule rule) {
        return toRequest(rule);
    }

    /**
     * Loads only the rules of the Agent's environment. A missing environment selects the project
     * default; an unknown environment is a hard error so the Agent never silently loads rules
     * from another environment. Expired rules are excluded before the scheduler catches up.
     */
    @Transactional
    public List<AgentRule> rulesForAgent(String projectCode, String environmentCode) {
        return rulesForAgent(projectCode, environmentCode, null, null);
    }

    /**
     * Loads rules targeted at this agent. A rule with no targetIps/targetAgentIds applies to the
     * whole environment; a targeted rule is delivered only when the peer address (TCP remoteAddr,
     * never X-Forwarded-For) and/or logical agentId match. Same-priority targeted rules are
     * ordered before catch-all rules so the agent's first match is the more specific one.
     */
    @Transactional
    public List<AgentRule> rulesForAgent(String projectCode, String environmentCode,
                                         String remoteAddress, String logicalAgentId) {
        Project project = projectRepository.findByCode(projectCode)
                .orElseThrow(() -> new NotFoundException("Project code '" + projectCode + "' not found"));
        var environment = projectService.resolveEnvironment(project.getId(), environmentCode);
        if (environment.isProduction()) {
            return List.of();
        }
        Long environmentId = environment.getId();
        Instant now = Instant.now();
        return ruleRepository
                .findByProjectIdAndEnabledTrueAndEnvironmentIdOrderByPriorityDescIdAsc(project.getId(), environmentId)
                .stream()
                .filter(r -> r.getExpiresAt() == null || r.getExpiresAt().isAfter(now))
                .filter(r -> targetsAgent(r, remoteAddress, logicalAgentId))
                .sorted(Comparator
                        .comparingInt(MethodMockRule::getPriority).reversed()
                        .thenComparing(Comparator.comparingInt(this::targetSpecificity).reversed())
                        .thenComparing(MethodMockRule::getId))
                .map(r -> new AgentRule(r.getId(), displayName(r), r.getClassName(), r.getMethodName(),
                        r.getParamTypes(), r.getArgMatchType(), r.getArgMatchValue(), r.getReturnJson()))
                .toList();
    }

    private boolean targetsAgent(MethodMockRule rule, String remoteAddress, String logicalAgentId) {
        if (!IpMatcher.matches(rule.getTargetIps(), remoteAddress)) {
            return false;
        }
        String targets = rule.getTargetAgentIds();
        if (targets == null || targets.isBlank()) {
            return true;
        }
        if (logicalAgentId == null || logicalAgentId.isBlank()) {
            return false;
        }
        for (String token : targets.split("[,\\s;]+")) {
            if (!token.isBlank() && token.equals(logicalAgentId.trim())) {
                return true;
            }
        }
        return false;
    }

    private int targetSpecificity(MethodMockRule rule) {
        boolean ip = rule.getTargetIps() != null && !rule.getTargetIps().isBlank();
        boolean agent = rule.getTargetAgentIds() != null && !rule.getTargetAgentIds().isBlank();
        return ip || agent ? 1 : 0;
    }

    /**
     * Method rules have no dedicated name column, so the agent receives a stable display label
     * built from the signature and the argument match condition. It ends up in invocation logs.
     */
    private String displayName(MethodMockRule rule) {
        String match = rule.getArgMatchType();
        if (rule.getArgMatchValue() == null || rule.getArgMatchValue().isBlank()) {
            return rule.getMethodName() + " [" + match + "]";
        }
        return rule.getMethodName() + " [" + match + "=" + rule.getArgMatchValue() + "]";
    }

    private void apply(MethodMockRule rule, Long projectId, MethodRuleRequest request,
                       Long existingEnvironmentId) {
        boolean annotationRule = AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource());
        String newClassName = request.className().trim();
        String newMethodName = request.methodName().trim();
        if (annotationRule && rule.getClassName() != null
                && (!newClassName.equals(rule.getClassName()) || !newMethodName.equals(rule.getMethodName()))) {
            throw new IllegalArgumentException("注解规则的类名/方法名由代码决定，不能在此修改");
        }
        if (annotationRule && request.environmentId() != null && rule.getEnvironmentId() != null
                && !request.environmentId().equals(rule.getEnvironmentId())) {
            throw new IllegalArgumentException("注解规则必须保留在原环境；请在对应环境重新扫描");
        }

        String matchType = request.argMatchType().trim().toUpperCase();
        String matchValue = request.argMatchValue();
        if (!"NONE".equals(matchType)) {
            if (matchValue == null || matchValue.isBlank()) {
                throw new IllegalArgumentException("argMatchValue is required when argMatchType is " + matchType);
            }
            if ("REGEX".equals(matchType)) {
                try {
                    Pattern.compile(matchValue);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("Invalid regex in argMatchValue: " + e.getDescription());
                }
            }
        } else {
            matchValue = null;
        }
        jsonSupport.requireValidJson(request.returnJson(), "returnJson");
        rule.setTargetIps(IpMatcher.normalize(request.targetIps()));
        rule.setTargetAgentIds(normalizeAgentIds(request.targetAgentIds()));

        boolean confirm = Boolean.TRUE.equals(request.confirmAnnotation());
        if (annotationRule && confirm && rule.getReturnType() != null
                && !Boolean.TRUE.equals(rule.getAnnotationValueProvided())
                && PlaceholderReturnGenerator.isPlaceholder(request.returnJson(), rule.getReturnType())) {
            throw new IllegalArgumentException("请先填写确认后的返回值，不能直接启用占位草稿");
        }

        boolean codeChanged = rule.getClassName() != null
                && (!newClassName.equals(rule.getClassName()) || !newMethodName.equals(rule.getMethodName()));
        Long oldEnvironmentId = rule.getEnvironmentId();

        rule.setClassName(newClassName);
        rule.setMethodName(newMethodName);
        rule.setArgMatchType(matchType);
        rule.setArgMatchValue(matchValue);
        rule.setReturnJson(request.returnJson());
        rule.setPriority(request.priority() == null ? 0 : request.priority());
        boolean enabled = request.enabled() == null || request.enabled();
        Long environmentId;
        if (request.environmentId() != null) {
            environmentId = projectService.requireProjectEnvironment(projectId, request.environmentId()).getId();
        } else if (existingEnvironmentId != null) {
            environmentId = existingEnvironmentId;
        } else {
            environmentId = projectService.ensureDefaultEnvironment(projectId).getId();
        }
        if (rule.getId() == null || enabled) {
            ProductionGuard.requireMockAllowed(
                    projectService.requireProjectEnvironment(projectId, environmentId));
        }
        rule.setEnvironmentId(environmentId);
        applyExpiry(rule, request);
        boolean environmentChanged = oldEnvironmentId != null && !oldEnvironmentId.equals(environmentId);

        if (annotationRule) {
            if (confirm) {
                rule.setAnnotationConfirmed(true);
            }
            requireAnnotationEnableAllowed(rule, enabled);
        }
        rule.setEnabled(enabled);

        if (!annotationRule && AnnotationRuleService.STATE_CONFLICT.equals(rule.getAnnotationState())
                && (codeChanged || environmentChanged)) {
            // The linked manual rule no longer targets the annotated method.
            rule.setAnnotationState(null);
            rule.setAgentId(null);
            rule.setAnnotationKey(null);
            rule.setMethodSignature(null);
            rule.setReturnType(null);
            rule.setAnnotationValueProvided(null);
            rule.setLastReportedAt(null);
            rule.setOrphanedAt(null);
        }

        // Saving only performs format validation. Class/method existence is validated by an
        // online Java agent, so a rule is always reset to UNVERIFIED and is never blocked by
        // the absence of an agent.
        rule.setValidationStatus("UNVERIFIED");
        rule.setValidationCode(null);
        rule.setValidationMessage("等待探针校验");
        rule.setValidatedAt(null);
    }

    private void applyExpiry(MethodMockRule rule, MethodRuleRequest request) {
        if (Boolean.TRUE.equals(request.permanent())) {
            rule.setExpiresAt(null);
        } else if (request.expiresAt() != null) {
            rule.setExpiresAt(request.expiresAt());
        } else if (rule.getId() == null) {
            rule.setExpiresAt(Instant.now().plusSeconds(DEFAULT_TTL_SECONDS));
        }
    }

    private void requireAnnotationEnableAllowed(MethodMockRule rule, boolean enabled) {
        if (!enabled || !AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())) {
            return;
        }
        if (AnnotationRuleService.STATE_ORPHANED.equals(rule.getAnnotationState())) {
            throw new IllegalArgumentException("注解已从代码移除（孤立规则），请先删除或重新扫描，不能直接启用");
        }
        if (!Boolean.TRUE.equals(rule.getAnnotationConfirmed())) {
            throw new IllegalArgumentException("注解草稿需人工确认返回值后才能启用");
        }
        if (rule.getReturnType() != null
                && !Boolean.TRUE.equals(rule.getAnnotationValueProvided())
                && PlaceholderReturnGenerator.isPlaceholder(rule.getReturnJson(), rule.getReturnType())) {
            throw new IllegalArgumentException("占位返回值未确认，请填写业务返回值并确认后再启用");
        }
    }

    private void requireNoConflict(MethodMockRule candidate, Long ignoreId) {
        String actor = AuditSupport.currentActor();
        List<Map<String, Object>> conflicts = ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(
                        candidate.getProjectId(), candidate.getEnvironmentId())
                .stream()
                .filter(other -> !Objects.equals(other.getId(), ignoreId))
                .filter(other -> candidate.getClassName().equals(other.getClassName()))
                .filter(other -> candidate.getMethodName().equals(other.getMethodName()))
                // Overloads share class and method but mock different parameter types; only
                // the exact same signature is a real conflict.
                .filter(other -> Objects.equals(
                        candidate.getParamTypes() == null ? "" : candidate.getParamTypes(),
                        other.getParamTypes() == null ? "" : other.getParamTypes()))
                .filter(other -> !actor.equals(ownerOf(other)))
                .map(other -> {
                    Map<String, Object> conflict = new LinkedHashMap<>();
                    conflict.put("ruleId", other.getId());
                    conflict.put("ruleName", displayName(other));
                    conflict.put("owner", ownerOf(other));
                    conflict.put("className", other.getClassName());
                    conflict.put("methodName", other.getMethodName());
                    conflict.put("enabled", other.isEnabled());
                    conflict.put("expiresAt", other.getExpiresAt());
                    return conflict;
                })
                .toList();
        if (!conflicts.isEmpty()) {
            throw new ConflictException(
                    "同一环境下已存在他人创建的同一方法 Mock，请确认是否仍然创建", conflicts);
        }
    }

    private void recordChange(MethodMockRule rule, String action, String versionSummary,
                              Map<String, Object> extra) {
        var version = versionService.record(rule.getProjectId(), rule.getEnvironmentId(), RESOURCE_TYPE,
                rule.getId(), toRequest(rule), versionSummary, null);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("className", rule.getClassName());
        detail.put("methodName", rule.getMethodName());
        detail.put("environmentId", rule.getEnvironmentId());
        detail.put("enabled", rule.isEnabled());
        detail.put("expiresAt", rule.getExpiresAt());
        detail.put("version", version.getVersionNumber());
        detail.put("versionSummary", version.getSummary());
        if (extra != null) {
            detail.putAll(extra);
        }
        String verb = switch (action) {
            case ActivityService.ACTION_CREATED -> "创建";
            case ActivityService.ACTION_UPDATED -> "更新";
            case ActivityService.ACTION_ENABLED -> "启用";
            case ActivityService.ACTION_DISABLED -> "停用";
            case ActivityService.ACTION_EXPIRED -> "到期自动停用";
            case ActivityService.ACTION_RESTORED -> "恢复";
            default -> "变更";
        };
        activityService.record(rule.getProjectId(), rule.getEnvironmentId(), action, RESOURCE_TYPE,
                rule.getId(), displayName(rule),
                verb + "方法规则「" + displayName(rule) + "」", detail);
    }

    private String ownerOf(MethodMockRule rule) {
        return rule.getCreatedBy() == null || rule.getCreatedBy().isBlank()
                ? AuditSupport.LOCAL_ACTOR : rule.getCreatedBy();
    }

    private MethodRuleRequest toRequest(MethodMockRule rule) {
        return new MethodRuleRequest(
                rule.getClassName(), rule.getMethodName(), rule.getArgMatchType(), rule.getArgMatchValue(),
                rule.getReturnJson(), rule.getPriority(), rule.isEnabled(), rule.getEnvironmentId(),
                Boolean.TRUE.equals(rule.getAnnotationConfirmed()), rule.getExpiresAt(),
                rule.getExpiresAt() == null, rule.getTargetIps(), rule.getTargetAgentIds());
    }

    private String normalizeAgentIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (String token : raw.split("[,\\s;]+")) {
            if (!token.isBlank()) {
                ids.add(token.trim());
            }
        }
        return ids.isEmpty() ? null : String.join(",", ids);
    }
}
