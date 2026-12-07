package com.example.mockplatform.service;

import com.example.mockplatform.dto.AgentAnnotation;
import com.example.mockplatform.dto.AgentAnnotationReport;
import com.example.mockplatform.dto.AnnotationReportResult;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Turns startup annotation scans into reviewable draft rules.
 *
 * <p>Drafts are always disabled and unconfirmed. Repeated scans update the same logical row
 * instead of creating duplicates, and a scan never overwrites a return value that a human already
 * reviewed or edited.</p>
 */
@Service
public class AnnotationRuleService {

    static final String SOURCE_ANNOTATION = "ANNOTATION";
    static final String SOURCE_MANUAL = "MANUAL";
    static final String STATE_ACTIVE = "ACTIVE";
    static final String STATE_ORPHANED = "ORPHANED";
    static final String STATE_CONFLICT = "CONFLICT";

    private final MethodMockRuleRepository ruleRepository;
    private final ProjectService projectService;
    private final JsonSupport jsonSupport;

    public AnnotationRuleService(MethodMockRuleRepository ruleRepository,
                                 ProjectService projectService,
                                 JsonSupport jsonSupport) {
        this.ruleRepository = ruleRepository;
        this.projectService = projectService;
        this.jsonSupport = jsonSupport;
    }

    @Transactional
    public AnnotationReportResult report(Project project, AgentAnnotationReport request) {
        Long environmentId = projectService
                .resolveEnvironment(project.getId(), request.environment()).getId();
        Instant now = Instant.now();
        Map<String, NormalizedAnnotation> reported = normalize(request.annotations());
        Set<String> reportedSignatures = new LinkedHashSet<>();
        int created = 0;
        int refreshed = 0;
        int conflicts = 0;

        for (NormalizedAnnotation annotation : reported.values()) {
            reportedSignatures.add(annotation.signature());
            String key = annotationKey(request.agentId(), project.getId(), environmentId, annotation.signature());
            Optional<MethodMockRule> existing = ruleRepository
                    .findFirstByProjectIdAndEnvironmentIdAndClassNameAndMethodNameAndParamTypesAndSourceOrderByIdAsc(
                            project.getId(), environmentId, annotation.className(), annotation.methodName(),
                            annotation.paramTypes(), SOURCE_ANNOTATION);
            if (existing.isPresent()) {
                refreshDraft(existing.get(), request.agentId(), key, annotation, now);
                refreshed++;
                continue;
            }
            Optional<MethodMockRule> manual = ruleRepository
                    .findFirstByProjectIdAndEnvironmentIdAndClassNameAndMethodNameAndSourceOrderByIdAsc(
                            project.getId(), environmentId, annotation.className(), annotation.methodName(),
                            SOURCE_MANUAL);
            if (manual.isPresent()) {
                linkConflict(manual.get(), request.agentId(), key, annotation, now);
                conflicts++;
                continue;
            }
            ruleRepository.save(newDraft(project.getId(), environmentId, request.agentId(), key, annotation, now));
            created++;
        }

        int orphaned = markOrphans(project.getId(), environmentId, request.agentId(),
                reportedSignatures, now);
        return new AnnotationReportResult(reported.size(), created, refreshed, conflicts, orphaned);
    }

    private void refreshDraft(MethodMockRule rule,
                              String agentId,
                              String key,
                              NormalizedAnnotation annotation,
                              Instant now) {
        String oldPlaceholder = PlaceholderReturnGenerator.placeholder(rule.getReturnType());
        rule.setSource(SOURCE_ANNOTATION);
        rule.setAgentId(agentId);
        rule.setAnnotationKey(key);
        rule.setParamTypes(annotation.paramTypes());
        rule.setMethodSignature(annotation.signature());
        rule.setReturnType(annotation.returnType());
        rule.setLastReportedAt(now);
        rule.setAnnotationState(STATE_ACTIVE);
        rule.setOrphanedAt(null);

        if (!Boolean.TRUE.equals(rule.getAnnotationConfirmed())) {
            boolean currentIsPlaceholder = rule.getReturnJson() == null
                    || rule.getReturnJson().isBlank()
                    || oldPlaceholder.equals(rule.getReturnJson());
            if (currentIsPlaceholder) {
                boolean provided = jsonSupport.readTreeStrictOrNull(annotation.returnJson()) != null;
                rule.setReturnJson(provided
                        ? annotation.returnJson()
                        : PlaceholderReturnGenerator.placeholder(annotation.returnType()));
                rule.setAnnotationValueProvided(provided);
            }
        }
    }

    private MethodMockRule newDraft(Long projectId,
                                    Long environmentId,
                                    String agentId,
                                    String key,
                                    NormalizedAnnotation annotation,
                                    Instant now) {
        MethodMockRule rule = new MethodMockRule();
        rule.setProjectId(projectId);
        rule.setEnvironmentId(environmentId);
        rule.setSource(SOURCE_ANNOTATION);
        rule.setAgentId(agentId);
        rule.setAnnotationKey(key);
        rule.setParamTypes(annotation.paramTypes());
        rule.setMethodSignature(annotation.signature());
        rule.setReturnType(annotation.returnType());
        rule.setClassName(annotation.className());
        rule.setMethodName(annotation.methodName());
        rule.setArgMatchType("NONE");
        rule.setArgMatchValue(null);
        boolean provided = jsonSupport.readTreeStrictOrNull(annotation.returnJson()) != null;
        rule.setReturnJson(provided
                ? annotation.returnJson()
                : PlaceholderReturnGenerator.placeholder(annotation.returnType()));
        rule.setAnnotationValueProvided(provided);
        rule.setAnnotationConfirmed(false);
        rule.setAnnotationState(STATE_ACTIVE);
        rule.setPriority(0);
        rule.setEnabled(false);
        rule.setValidationStatus("UNVERIFIED");
        rule.setValidationCode(null);
        rule.setValidationMessage("注解草稿，尚未确认启用");
        rule.setValidatedAt(null);
        rule.setLastReportedAt(now);
        return rule;
    }

    /**
     * A hand-written rule already owns this class#method. Instead of creating a duplicate, attach
     * the annotation metadata to it and surface a conflict for review. Matching fields are
     * deliberately untouched.
     */
    private void linkConflict(MethodMockRule manual,
                              String agentId,
                              String key,
                              NormalizedAnnotation annotation,
                              Instant now) {
        manual.setAnnotationState(STATE_CONFLICT);
        manual.setAgentId(agentId);
        manual.setAnnotationKey(key);
        manual.setMethodSignature(annotation.signature());
        manual.setReturnType(annotation.returnType());
        manual.setAnnotationValueProvided(jsonSupport.readTreeStrictOrNull(annotation.returnJson()) != null);
        manual.setLastReportedAt(now);
        manual.setOrphanedAt(null);
        ruleRepository.save(manual);
    }

    private int markOrphans(Long projectId,
                            Long environmentId,
                            String agentId,
                            Set<String> reportedSignatures,
                            Instant now) {
        int orphaned = 0;
        List<MethodMockRule> linked = new ArrayList<>(
                ruleRepository.findByProjectIdAndEnvironmentIdAndAnnotationStateAndAgentId(
                        projectId, environmentId, STATE_ACTIVE, agentId));
        linked.addAll(ruleRepository.findByProjectIdAndEnvironmentIdAndAnnotationStateAndAgentId(
                projectId, environmentId, STATE_CONFLICT, agentId));
        for (MethodMockRule rule : linked) {
            if (rule.getMethodSignature() != null && reportedSignatures.contains(rule.getMethodSignature())) {
                continue;
            }
            if (SOURCE_ANNOTATION.equals(rule.getSource())) {
                rule.setAnnotationState(STATE_ORPHANED);
                rule.setOrphanedAt(now);
                ruleRepository.save(rule);
                orphaned++;
            } else {
                clearAnnotationLink(rule);
                ruleRepository.save(rule);
            }
        }
        return orphaned;
    }

    private void clearAnnotationLink(MethodMockRule rule) {
        rule.setAnnotationState(null);
        rule.setAgentId(null);
        rule.setAnnotationKey(null);
        rule.setMethodSignature(null);
        rule.setReturnType(null);
        rule.setAnnotationValueProvided(null);
        rule.setLastReportedAt(null);
        rule.setOrphanedAt(null);
    }

    private Map<String, NormalizedAnnotation> normalize(List<AgentAnnotation> annotations) {
        Map<String, NormalizedAnnotation> normalized = new LinkedHashMap<>();
        for (AgentAnnotation annotation : annotations) {
            if (annotation == null || annotation.className() == null || annotation.methodName() == null
                    || annotation.className().isBlank() || annotation.methodName().isBlank()) {
                continue;
            }
            String className = annotation.className().trim();
            String methodName = annotation.methodName().trim();
            String paramTypes = annotation.paramTypes() == null ? "" : annotation.paramTypes().stream()
                    .map(value -> value == null ? "" : value.trim())
                    .reduce((left, right) -> left + "," + right)
                    .orElse("");
            String signature = className + "#" + methodName + "(" + paramTypes + ")";
            String returnType = annotation.returnType() == null || annotation.returnType().isBlank()
                    ? "java.lang.Object" : annotation.returnType().trim();
            String returnJson = annotation.returnJson() == null ? "" : annotation.returnJson();
            normalized.put(signature, new NormalizedAnnotation(
                    className, methodName, paramTypes, signature, returnType, returnJson));
        }
        return normalized;
    }

    private String annotationKey(String agentId, Long projectId, Long environmentId, String signature) {
        return agentId + "|" + projectId + "|" + environmentId + "|" + sha256(signature);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                builder.append(Character.forDigit((b >> 4) & 0xF, 16));
                builder.append(Character.forDigit(b & 0xF, 16));
            }
            return builder.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private record NormalizedAnnotation(String className,
                                        String methodName,
                                        String paramTypes,
                                        String signature,
                                        String returnType,
                                        String returnJson) {
    }
}
