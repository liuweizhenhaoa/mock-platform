package com.example.mockplatform.service;

import com.example.mockplatform.common.ImportException;
import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.BodyCondition;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.ExportBundle;
import com.example.mockplatform.dto.FaultInjection;
import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ImportError;
import com.example.mockplatform.dto.ImportPreview;
import com.example.mockplatform.dto.ImportResult;
import com.example.mockplatform.dto.MatchCondition;
import com.example.mockplatform.dto.MethodRuleRequest;
import com.example.mockplatform.dto.ProjectCloneRequest;
import com.example.mockplatform.dto.MqRuleRequest;
import com.example.mockplatform.dto.MqTopicRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ResponseSequence;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MethodMockRule;
import com.example.mockplatform.entity.MqRule;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.CurrentUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Project configuration export/import.
 *
 * <p>Exports are credential-free snapshots of project, environments and mock configuration.
 * Imports are validated as a whole before any row is written; validation problems are returned
 * per file path / rule / field and the transaction is rolled back. Cache values, MQ messages,
 * logs, tokens, owners and audit columns are deliberately out of scope.</p>
 */
@Slf4j
@Service
public class PortabilityService {

    public static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    private static final int SCHEMA_VERSION = ExportBundle.CURRENT_SCHEMA_VERSION;
    private static final String DEFAULT_ENV_CODE = "default";
    private static final String DEFAULT_ENV_NAME = "默认环境";
    private static final String DEFAULT_ENV_DESCRIPTION = "未指定 X-Mock-Env 时使用；不可删除";
    private static final Pattern CODE_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Set<String> HTTP_METHODS =
            Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "ANY");
    private static final Set<String> BODY_MATCH_TYPES = Set.of("NONE", "EXACT", "CONTAINS", "JSON");
    private static final Set<String> ARG_MATCH_TYPES = Set.of("NONE", "EQUALS", "CONTAINS", "REGEX");
    private static final Set<String> MQ_MATCH_TYPES = Set.of("ANY", "CONTAINS", "REGEX");

    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository httpRuleRepository;
    private final MethodMockRuleRepository methodRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final ProjectService projectService;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final ObjectMapper objectMapper;

    public PortabilityService(ProjectRepository projectRepository,
                              EnvironmentRepository environmentRepository,
                              HttpMockRuleRepository httpRuleRepository,
                              MethodMockRuleRepository methodRuleRepository,
                              MqTopicRepository mqTopicRepository,
                              MqRuleRepository mqRuleRepository,
                              ProjectService projectService,
                              HttpRuleService httpRuleService,
                              MethodRuleService methodRuleService,
                              MqService mqService,
                              ObjectMapper objectMapper) {
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.httpRuleRepository = httpRuleRepository;
        this.methodRuleRepository = methodRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.projectService = projectService;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ export

    @Transactional(readOnly = true)
    public ExportBundle export(Long projectId) {
        Project project = projectRepository.findById(projectId)
                .orElseThrow(() -> new NotFoundException("Project " + projectId + " not found"));
        List<Environment> environments = environmentRepository.findByProjectIdOrderByIdAsc(projectId)
                .stream()
                // Personal workspaces are never exported: they are user-specific scratch space.
                .filter(environment -> !"PRIVATE".equalsIgnoreCase(environment.getVisibility()))
                .toList();
        Map<Long, String> environmentCodes = new LinkedHashMap<>();
        for (Environment environment : environments) {
            environmentCodes.put(environment.getId(), environment.getCode());
        }
        List<ExportBundle.HttpRuleData> httpRules =
                httpRuleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId).stream()
                        .filter(rule -> rule.getEnvironmentId() == null
                                || environmentCodes.containsKey(rule.getEnvironmentId()))
                        .map(rule -> new ExportBundle.HttpRuleData(
                                environmentCodes.get(rule.getEnvironmentId()),
                                rule.getName(), rule.getPath(), rule.getMethod(), rule.getTargetHost(),
                                readStringMap(rule.getMatchHeaders()),
                                readStringMap(rule.getMatchQuery()),
                                rule.getBodyMatchType(), rule.getBodyMatchValue(),
                                readListMap(rule.getResponseHeaders()),
                                rule.getStatusCode(), rule.getContentType(), rule.getResponseBody(),
                                rule.getDelayMs(), rule.getPriority(), rule.isEnabled(),
                                rule.getSourceIps(), matchBodyOf(rule.getMatchBody()),
                                matchConditionsOf(rule.getMatchConditions()),
                                rule.getFaultInjection(), rule.getResponseSequence()))
                        .toList();
        List<ExportBundle.MethodRuleData> methodRules =
                methodRuleRepository.findByProjectIdOrderByPriorityDescIdAsc(projectId).stream()
                        .filter(rule -> rule.getEnvironmentId() == null
                                || environmentCodes.containsKey(rule.getEnvironmentId()))
                        .map(rule -> new ExportBundle.MethodRuleData(
                                environmentCodes.get(rule.getEnvironmentId()),
                                rule.getClassName(), rule.getMethodName(),
                                rule.getArgMatchType(), rule.getArgMatchValue(),
                                rule.getReturnJson(), rule.getPriority(), rule.isEnabled(),
                                rule.getTargetIps(), rule.getTargetAgentIds(),
                                exportMethodSource(rule), blankToNull(rule.getAgentId()),
                                blankToNull(rule.getParamTypes()), blankToNull(rule.getMethodSignature()),
                                blankToNull(rule.getReturnType()), blankToNull(rule.getAnnotationState()),
                                rule.getAnnotationConfirmed(), rule.getAnnotationValueProvided(),
                                blankToNull(rule.getAnnotationKey()),
                                formatInstant(rule.getLastReportedAt()),
                                formatInstant(rule.getOrphanedAt())))
                        .toList();
        List<ExportBundle.MqTopicData> topics = new ArrayList<>();
        for (MqTopic topic : mqTopicRepository.findByProjectIdOrderByIdAsc(projectId)) {
            List<ExportBundle.MqRuleData> rules = mqRuleRepository.findByTopicIdOrderByIdAsc(topic.getId())
                    .stream()
                    .filter(rule -> rule.getEnvironmentId() == null
                            || environmentCodes.containsKey(rule.getEnvironmentId()))
                    .map(rule -> new ExportBundle.MqRuleData(
                            rule.getName(), rule.getMatchType(), rule.getMatchValue(),
                            rule.getReplyBody(), rule.getDelayMs(), rule.isEnabled(),
                            environmentCodes.get(rule.getEnvironmentId())))
                    .toList();
            topics.add(new ExportBundle.MqTopicData(topic.getName(), topic.getDescription(), rules));
        }
        ExportBundle.ProjectData data = new ExportBundle.ProjectData(
                project.getCode(), project.getName(), project.getDescription(),
                environments.stream()
                        .map(env -> new ExportBundle.EnvironmentData(
                                env.getCode(), env.getName(), env.getDescription(), env.isDefault(),
                                env.isProduction()))
                        .toList(),
                httpRules, methodRules, topics);
        return new ExportBundle(SCHEMA_VERSION, Instant.now().toString(), platformVersion(), data);
    }

    private String platformVersion() {
        String version = PortabilityService.class.getPackage().getImplementationVersion();
        return version == null || version.isBlank() ? "1.0.0" : version;
    }

    // ----------------------------------------------------------------- clone

    /**
     * Deep-copies a project's portable configuration into a new project. All cloned mock rules
     * start disabled (so a copy never answers live traffic by accident) while environment
     * production flags are preserved; tokens, grants, cache, messages and logs are not copied.
     */
    @Transactional
    public ImportResult cloneProject(Long projectId, ProjectCloneRequest request) {
        Project source = projectService.get(projectId);
        String code = request != null && request.code() != null && !request.code().isBlank()
                ? request.code().trim() : suggestCopyCode(source.getCode());
        if (projectRepository.existsByCode(code)) {
            throw new IllegalArgumentException("Project code '" + code + "' already exists");
        }
        String name = request != null && request.name() != null && !request.name().isBlank()
                ? request.name().trim() : copyName(source.getName());
        ExportBundle exported = export(projectId);
        ExportBundle.ProjectData data = exported.project();
        List<ExportBundle.HttpRuleData> httpRules = data.httpRules().stream()
                .map(rule -> new ExportBundle.HttpRuleData(
                        rule.environment(), rule.name(), rule.path(), rule.method(), rule.targetHost(),
                        rule.matchHeaders(), rule.matchQuery(), rule.bodyMatchType(),
                        rule.bodyMatchValue(), rule.responseHeaders(), rule.statusCode(),
                        rule.contentType(), rule.responseBody(), rule.delayMs(), rule.priority(),
                        false, rule.sourceIps(), rule.matchBody(), rule.matchConditions(),
                        rule.faultInjection(), rule.responseSequence()))
                .toList();
        List<ExportBundle.MethodRuleData> methodRules = data.methodRules().stream()
                .map(rule -> new ExportBundle.MethodRuleData(
                        rule.environment(), rule.className(), rule.methodName(),
                        rule.argMatchType(), rule.argMatchValue(), rule.returnJson(),
                        rule.priority(), false, rule.targetIps(), rule.targetAgentIds(),
                        rule.source(), rule.agentId(), rule.paramTypes(), rule.methodSignature(),
                        rule.returnType(), rule.annotationState(), rule.annotationConfirmed(),
                        rule.annotationValueProvided(), rule.annotationKey(),
                        rule.lastReportedAt(), rule.orphanedAt()))
                .toList();
        List<ExportBundle.MqTopicData> topics = data.mqTopics().stream()
                .map(topic -> new ExportBundle.MqTopicData(topic.name(), topic.description(),
                        topic.rules().stream()
                                .map(rule -> new ExportBundle.MqRuleData(
                                        rule.name(), rule.matchType(), rule.matchValue(),
                                        rule.replyBody(), rule.delayMs(), false, rule.environment()))
                                .toList()))
                .toList();
        ExportBundle copy = new ExportBundle(SCHEMA_VERSION, Instant.now().toString(),
                platformVersion(), new ExportBundle.ProjectData(
                        code, name, data.description(), data.environments(), httpRules, methodRules, topics));
        ParsedProject parsed;
        try {
            parsed = parse(objectMapper.writeValueAsBytes(copy));
        } catch (IOException e) {
            throw new IllegalStateException("Unable to serialize project clone", e);
        }
        Simulation simulation = simulate(parsed, null, true);
        Project target = projectService.create(
                new ProjectRequest(code, name, data.description()), CurrentUser.username());
        Map<String, ImportPreview.CategoryCounts> counts = apply(parsed, simulation, target);
        log.info("Cloned project '{}' into '{}' with {} environments",
                source.getCode(), target.getCode(), data.environments().size());
        return new ImportResult(target.getId(), target.getCode(), target.getName(), "clone", counts,
                List.of("已复制环境与 Mock 配置；规则默认停用，令牌、授权、Cache、消息与日志不复制"));
    }

    private String copyName(String sourceName) {
        String base = sourceName == null || sourceName.isBlank() ? "项目" : sourceName.trim();
        return (base.length() > 124 ? base.substring(0, 124) : base) + "（副本）";
    }

    // ---------------------------------------------------------------- dry-run

    @Transactional(readOnly = true)
    public ImportPreview dryRun(byte[] bytes) {
        ParsedProject parsed = parse(bytes);
        Project existing = projectRepository.findByCode(parsed.code()).orElse(null);
        Simulation simulation = simulate(parsed, existing, true);
        List<String> conflicts = new ArrayList<>(parsed.notes());
        if (existing != null) {
            conflicts.add(0, "项目编码 " + parsed.code() + " 已存在：可合并到已有项目，或新建副本（编码 "
                    + suggestCopyCode(parsed.code()) + "）");
        }
        String defaultNote = defaultEnvironmentConflict(parsed, existing);
        if (defaultNote != null) {
            conflicts.add(defaultNote);
        }
        return new ImportPreview(
                String.valueOf(parsed.schemaVersion()), parsed.code(), parsed.name(), existing != null,
                existing == null ? null : suggestCopyCode(parsed.code()),
                counts(simulation), conflicts, true);
    }

    // ---------------------------------------------------------------- execute

    @Transactional
    public ImportResult execute(byte[] bytes, String modeRaw) {
        CurrentUser.requireAdmin();
        ParsedProject parsed = parse(bytes);
        Project existing = projectRepository.findByCode(parsed.code()).orElse(null);
        Mode mode = Mode.parse(modeRaw, existing != null);
        Project target = resolveTarget(parsed, existing, mode);
        boolean merge = existing != null && mode == Mode.MERGE;
        Simulation simulation = simulate(parsed, merge ? existing : null, true);
        List<String> notes = new ArrayList<>(parsed.notes());
        notes.add("导入只新增或覆盖文件内出现的配置，不会删除目标项目中不在文件里的规则、环境或 Topic；不存在双向同步。");
        if (existing != null && mode == Mode.COPY) {
            notes.add("已新建副本项目 " + target.getCode() + "，原项目保持不变");
        } else if (existing != null) {
            notes.add("已合并到项目 " + target.getCode() + "；同名项目保留原有名称与描述");
        }
        String defaultNote = defaultEnvironmentConflict(parsed, existing);
        if (defaultNote != null) {
            notes.add(defaultNote);
        }
        Map<String, ImportPreview.CategoryCounts> counts = apply(parsed, simulation, target);
        return new ImportResult(target.getId(), target.getCode(), target.getName(),
                mode.name().toLowerCase(Locale.ROOT), counts, notes);
    }

    /** Import is all-or-nothing: any rule bound for a production environment aborts the import. */
    private void requireImportAllowed(Environment environment, String resource) {
        if (environment != null && environment.isProduction()) {
            throw new IllegalArgumentException(
                    "生产环境（" + environment.getCode() + "）禁止导入 Mock 规则：" + resource);
        }
    }

    private Project resolveTarget(ParsedProject parsed, Project existing, Mode mode) {
        if (existing != null && mode == Mode.MERGE) {
            return existing;
        }
        String code = existing == null ? parsed.code() : suggestCopyCode(parsed.code());
        String name = existing == null ? parsed.name() : parsed.name() + " (副本)";
        ProjectRequest request = new ProjectRequest(code, name, parsed.description());
        Project created = projectService.create(request, CurrentUser.username());
        log.info("Imported configuration created project '{}' from exported code '{}'",
                created.getCode(), parsed.code());
        return created;
    }

    private String suggestCopyCode(String baseCode) {
        String base = baseCode;
        if (base.length() > 60) {
            base = base.substring(0, 60);
        }
        for (int suffix = 2; suffix < 10_000; suffix++) {
            String candidate = base + "-" + suffix;
            if (!projectRepository.existsByCode(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Unable to allocate a unique project code for " + baseCode);
    }

    // ------------------------------------------------------------------ apply

    private Map<String, ImportPreview.CategoryCounts> apply(ParsedProject parsed, Simulation simulation,
                                                            Project target) {
        Map<String, Environment> environments = new LinkedHashMap<>();
        for (Environment environment : environmentRepository.findByProjectIdOrderByIdAsc(target.getId())) {
            environments.put(environment.getCode(), environment);
        }
        for (EnvAction action : simulation.environments()) {
            if (action.kind() == Kind.SKIP) {
                continue;
            }
            EnvEntry entry = action.entry();
            Environment current = environments.get(entry.code());
            if (current == null) {
                Environment created = projectService.createEnvironment(target.getId(),
                        new EnvironmentRequest(entry.code(), entry.name(), entry.description(),
                                entry.production()));
                environments.put(created.getCode(), created);
            } else {
                Environment updated = projectService.updateEnvironment(current.getId(),
                        new EnvironmentUpdateRequest(entry.name(), entry.description(), entry.production()));
                environments.put(updated.getCode(), updated);
            }
        }

        for (HttpAction action : simulation.httpRules()) {
            if (action.kind() == Kind.SKIP) {
                continue;
            }
            HttpEntry entry = action.entry();
            Environment environment = environments.get(entry.environment());
            requireImportAllowed(environment, "HTTP 规则「" + entry.name() + "」");
            HttpRuleRequest request = new HttpRuleRequest(
                    entry.name(), entry.path(), entry.method(), entry.matchHeaders(), entry.matchQuery(),
                    entry.bodyMatchType(), entry.bodyMatchValue(), entry.statusCode(), entry.contentType(),
                    entry.responseBody(), entry.responseHeaders(), entry.delayMs(), entry.priority(),
                    entry.enabled(), environment.getId(), null, true,
                    entry.sourceIps(), entry.targetHost(), entry.matchBody(), entry.responseSequence(),
                    entry.matchConditions(), entry.faultInjection());
            if (action.kind() == Kind.CREATE) {
                httpRuleService.create(target.getId(), request);
            } else {
                httpRuleService.update(action.existing().getId(), request);
            }
        }

        for (MethodAction action : simulation.methodRules()) {
            if (action.kind() == Kind.SKIP) {
                continue;
            }
            MethodEntry entry = action.entry();
            Environment environment = environments.get(entry.environment());
            requireImportAllowed(environment, "方法规则 " + entry.className() + "#" + entry.methodName());
            MethodRuleRequest request = new MethodRuleRequest(
                    entry.className(), entry.methodName(), entry.argMatchType(), entry.argMatchValue(),
                    entry.returnJson(), entry.priority(), entry.enabled(), environment.getId(),
                    entry.annotationConfirmed(), null, true, entry.targetIps(), entry.targetAgentIds());
            MethodRuleService.RuleOrigin origin = originOf(entry);
            if (action.kind() == Kind.CREATE) {
                methodRuleService.createImported(target.getId(), request, false, null, origin);
            } else {
                methodRuleService.updateImported(action.existing().getId(), request, false, null, origin);
            }
        }

        Map<String, MqTopic> topics = new LinkedHashMap<>();
        for (MqTopic topic : mqTopicRepository.findByProjectIdOrderByIdAsc(target.getId())) {
            topics.put(topic.getName(), topic);
        }
        Map<TopicEntry, MqTopic> appliedTopics = new LinkedHashMap<>();
        for (TopicAction action : simulation.topics()) {
            TopicEntry entry = action.entry();
            if (action.kind() == Kind.SKIP) {
                appliedTopics.put(entry,
                        action.existing() != null ? action.existing() : topics.get(entry.name()));
                continue;
            }
            if (action.kind() == Kind.CREATE) {
                MqTopic created = mqService.createTopic(target.getId(),
                        new MqTopicRequest(entry.name(), entry.description()));
                topics.put(created.getName(), created);
                appliedTopics.put(entry, created);
            } else {
                MqTopic existing = action.existing();
                if (!Objects.equals(existing.getDescription(), entry.description())) {
                    existing.setDescription(entry.description());
                    existing = mqTopicRepository.save(existing);
                }
                appliedTopics.put(entry, existing);
            }
        }
        for (MqRuleAction action : simulation.mqRules()) {
            if (action.kind() == Kind.SKIP) {
                continue;
            }
            MqTopic topic = appliedTopics.get(action.topic());
            if (topic == null) {
                throw new IllegalStateException("MQ topic was not created for rule " + action.entry().name());
            }
            MqRuleEntry entry = action.entry();
            Environment environment = environments.get(entry.environment());
            if (environment == null) {
                throw new IllegalStateException("MQ rule " + entry.name()
                        + " references unknown environment " + entry.environment());
            }
            requireImportAllowed(environment, "MQ 规则「" + entry.name() + "」");
            MqRuleRequest request = new MqRuleRequest(
                    entry.name(), entry.matchType(), entry.matchValue(), entry.replyBody(),
                    entry.delayMs(), entry.enabled(), null, true, environment.getId());
            if (action.kind() == Kind.CREATE) {
                mqService.createRule(topic.getId(), request);
            } else {
                mqService.updateRule(action.existing().getId(), request);
            }
        }
        return counts(simulation);
    }

    // -------------------------------------------------------------- simulation

    private Simulation simulate(ParsedProject parsed, Project target, boolean assumeDefaultEnv) {
        Map<String, Environment> environments = new LinkedHashMap<>();
        Map<String, HttpMockRule> httpByKey = new LinkedHashMap<>();
        Map<String, MethodMockRule> methodByKey = new LinkedHashMap<>();
        Map<String, MqTopic> topicsByName = new LinkedHashMap<>();
        Map<Long, Map<String, MqRule>> mqRulesByTopicAndName = new LinkedHashMap<>();
        Map<Long, String> environmentCodes = new LinkedHashMap<>();
        if (target != null) {
            for (Environment environment : environmentRepository.findByProjectIdOrderByIdAsc(target.getId())) {
                environments.put(environment.getCode(), environment);
                environmentCodes.put(environment.getId(), environment.getCode());
            }
            for (HttpMockRule rule : httpRuleRepository.findByProjectIdOrderByPriorityDescIdAsc(target.getId())) {
                httpByKey.put(httpKey(environmentCodes.get(rule.getEnvironmentId()), rule.getName(),
                        rule.getMethod(), rule.getPath(), rule.getTargetHost()), rule);
            }
            for (MethodMockRule rule : methodRuleRepository.findByProjectIdOrderByPriorityDescIdAsc(target.getId())) {
                methodByKey.put(methodKey(environmentCodes.get(rule.getEnvironmentId()), rule.getClassName(),
                        rule.getMethodName(), rule.getArgMatchType(), rule.getArgMatchValue(),
                        rule.getParamTypes()), rule);
            }
            for (MqTopic topic : mqTopicRepository.findByProjectIdOrderByIdAsc(target.getId())) {
                topicsByName.put(topic.getName(), topic);
                Map<String, MqRule> rules = new LinkedHashMap<>();
                for (MqRule rule : mqRuleRepository.findByTopicIdOrderByIdAsc(topic.getId())) {
                    rules.put(mqRuleKey(environmentCodes.get(rule.getEnvironmentId()), rule.getName()), rule);
                }
                mqRulesByTopicAndName.put(topic.getId(), rules);
            }
        } else if (assumeDefaultEnv) {
            Environment synthetic = new Environment();
            synthetic.setCode(DEFAULT_ENV_CODE);
            synthetic.setName(DEFAULT_ENV_NAME);
            synthetic.setDescription(DEFAULT_ENV_DESCRIPTION);
            synthetic.setDefault(true);
            environments.put(DEFAULT_ENV_CODE, synthetic);
        }

        List<EnvAction> envActions = new ArrayList<>();
        Set<String> seenEnvironments = new LinkedHashSet<>();
        for (EnvEntry entry : parsed.environments()) {
            Environment existing = environments.get(entry.code());
            Kind kind;
            if (!seenEnvironments.add(entry.code())) {
                kind = Kind.SKIP;
            } else if (existing == null) {
                kind = Kind.CREATE;
            } else if (Objects.equals(existing.getName(), entry.name())
                    && Objects.equals(existing.getDescription(), entry.description())) {
                kind = Kind.SKIP;
            } else {
                kind = Kind.UPDATE;
            }
            envActions.add(new EnvAction(entry, existing, kind));
        }

        List<HttpAction> httpActions = new ArrayList<>();
        Set<String> seenHttp = new LinkedHashSet<>();
        for (HttpEntry entry : parsed.httpRules()) {
            String key = httpKey(entry);
            HttpMockRule existing = target == null ? null : httpByKey.get(key);
            Kind kind;
            if (!seenHttp.add(key)) {
                kind = Kind.SKIP;
            } else if (existing == null) {
                kind = Kind.CREATE;
            } else if (httpEquals(entry, existing)) {
                kind = Kind.SKIP;
            } else {
                kind = Kind.UPDATE;
            }
            httpActions.add(new HttpAction(entry, existing, kind));
        }

        List<MethodAction> methodActions = new ArrayList<>();
        Set<String> seenMethod = new LinkedHashSet<>();
        for (MethodEntry entry : parsed.methodRules()) {
            String key = methodKey(entry);
            MethodMockRule existing = target == null ? null : methodByKey.get(key);
            Kind kind;
            if (!seenMethod.add(key)) {
                kind = Kind.SKIP;
            } else if (existing == null) {
                kind = Kind.CREATE;
            } else if (methodEquals(entry, existing)) {
                kind = Kind.SKIP;
            } else {
                kind = Kind.UPDATE;
            }
            methodActions.add(new MethodAction(entry, existing, kind));
        }

        List<TopicAction> topicActions = new ArrayList<>();
        Set<String> seenTopics = new LinkedHashSet<>();
        Map<TopicEntry, MqTopic> topicLookup = new LinkedHashMap<>();
        for (TopicEntry entry : parsed.topics()) {
            MqTopic existing = target == null ? null : topicsByName.get(entry.name());
            Kind kind;
            if (!seenTopics.add(entry.name())) {
                kind = Kind.SKIP;
            } else if (existing == null) {
                kind = Kind.CREATE;
            } else if (Objects.equals(existing.getDescription(), entry.description())) {
                kind = Kind.SKIP;
            } else {
                kind = Kind.UPDATE;
            }
            topicLookup.put(entry, existing);
            topicActions.add(new TopicAction(entry, existing, kind));
        }

        List<MqRuleAction> mqRuleActions = new ArrayList<>();
        for (TopicEntry topic : parsed.topics()) {
            MqTopic existingTopic = topicLookup.get(topic);
            Map<String, MqRule> existingRules = existingTopic == null
                    ? Map.of()
                    : mqRulesByTopicAndName.getOrDefault(existingTopic.getId(), Map.of());
            Set<String> seenRules = new LinkedHashSet<>();
            for (MqRuleEntry entry : topic.rules()) {
                String key = mqRuleKey(entry.environment(), entry.name());
                MqRule existing = existingRules.get(key);
                Kind kind;
                if (!seenRules.add(key)) {
                    kind = Kind.SKIP;
                } else if (existing == null) {
                    kind = Kind.CREATE;
                } else if (mqRuleEquals(entry, existing)) {
                    kind = Kind.SKIP;
                } else {
                    kind = Kind.UPDATE;
                }
                mqRuleActions.add(new MqRuleAction(topic, entry, existing, kind));
            }
        }

        return new Simulation(envActions, httpActions, methodActions, topicActions, mqRuleActions);
    }

    private Map<String, ImportPreview.CategoryCounts> counts(Simulation simulation) {
        Map<String, ImportPreview.CategoryCounts> counts = new LinkedHashMap<>();
        counts.put("environments", count(simulation.environments().stream().map(EnvAction::kind).toList()));
        counts.put("httpRules", count(simulation.httpRules().stream().map(HttpAction::kind).toList()));
        counts.put("methodRules", count(simulation.methodRules().stream().map(MethodAction::kind).toList()));
        counts.put("mqTopics", count(simulation.topics().stream().map(TopicAction::kind).toList()));
        counts.put("mqRules", count(simulation.mqRules().stream().map(MqRuleAction::kind).toList()));
        return counts;
    }

    private ImportPreview.CategoryCounts count(List<Kind> kinds) {
        int create = 0;
        int update = 0;
        int skip = 0;
        for (Kind kind : kinds) {
            switch (kind) {
                case CREATE -> create++;
                case UPDATE -> update++;
                case SKIP -> skip++;
            }
        }
        return new ImportPreview.CategoryCounts(create, update, skip);
    }

    private String defaultEnvironmentConflict(ParsedProject parsed, Project existing) {
        String fileDefault = parsed.environments().stream()
                .filter(EnvEntry::isDefault)
                .map(EnvEntry::code)
                .findFirst()
                .orElse(null);
        if (fileDefault == null) {
            return null;
        }
        String targetDefault;
        if (existing == null) {
            targetDefault = DEFAULT_ENV_CODE;
        } else {
            targetDefault = environmentRepository.findByProjectIdAndIsDefaultTrue(existing.getId()).stream()
                    .map(Environment::getCode)
                    .findFirst()
                    .orElse(null);
        }
        if (targetDefault != null && !targetDefault.equals(fileDefault)) {
            return "默认环境冲突：文件默认环境为 " + fileDefault + "，目标项目保留现有默认环境 "
                    + targetDefault + "（一个项目只能有一个默认环境）";
        }
        return null;
    }

    // ------------------------------------------------------------------ parse

    private ParsedProject parse(byte[] bytes) {
        if (bytes == null) {
            throw ImportException.validation("Import file is required",
                    List.of(new ImportError("file", null, "file", "导入文件为空")));
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw ImportException.tooLarge(bytes.length);
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(bytes);
        } catch (IOException e) {
            throw ImportException.validation("Import file is not valid JSON",
                    List.of(new ImportError("file", null, "file", "JSON 解析失败：" + e.getMessage())));
        }
        if (root == null || !root.isObject()) {
            throw ImportException.validation("Import file must be a JSON object",
                    List.of(new ImportError("file", null, "file", "文件根节点必须是 JSON 对象")));
        }
        JsonNode schemaNode = root.get("schemaVersion");
        if (schemaNode == null || !schemaNode.isInt()
                || schemaNode.asInt() < 1 || schemaNode.asInt() > SCHEMA_VERSION) {
            String found = schemaNode == null ? "missing" : schemaNode.toString();
            throw ImportException.unsupportedSchema(
                    "Unsupported schemaVersion " + found + "; this platform supports 1 to "
                            + SCHEMA_VERSION);
        }
        int fileSchemaVersion = schemaNode.asInt();
        List<ImportError> errors = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        if (fileSchemaVersion < SCHEMA_VERSION) {
            notes.add("文件 schemaVersion 为 " + fileSchemaVersion
                    + "，已按兼容模式导入；IP 定向等新增字段按空值处理");
        }
        JsonNode projectNode = root.get("project");
        if (projectNode == null || !projectNode.isObject()) {
            errors.add(new ImportError("project", null, "project", "缺少 project 对象"));
            throw ImportException.validation("Import validation failed", errors);
        }

        String code = requiredCode(projectNode, "code", "project", null, errors);
        String name = requiredText(projectNode, "name", "project", null, 128, errors);
        String description = optionalText(projectNode, "description", "project", null, 512, errors);

        List<EnvEntry> environments = new ArrayList<>();
        Set<String> environmentCodes = new LinkedHashSet<>();
        boolean defaultSeen = false;
        JsonNode envsNode = projectNode.get("environments");
        if (envsNode != null && !envsNode.isNull()) {
            if (!envsNode.isArray()) {
                errors.add(new ImportError("project.environments", null, "environments", "必须是数组"));
            } else {
                for (int i = 0; i < envsNode.size(); i++) {
                    String file = "project.environments[" + i + "]";
                    JsonNode node = envsNode.get(i);
                    if (!node.isObject()) {
                        errors.add(new ImportError(file, null, "environment", "必须是对象"));
                        continue;
                    }
                    String envCode = requiredCode(node, "code", file, null, errors);
                    String envName = requiredText(node, "name", file, null, 128, errors);
                    String envDescription = optionalText(node, "description", file, null, 512, errors);
                    boolean isDefault = boolValue(node, "isDefault", false, file, null, errors);
                    // Absent in old packs: leave null so the prod/production code heuristic
                    // still applies instead of silently marking the environment mockable.
                    Boolean production = node.has("production") && !node.get("production").isNull()
                            ? boolValue(node, "production", false, file, null, errors) : null;
                    if (isDefault && defaultSeen) {
                        errors.add(new ImportError(file, null, "isDefault", "最多只能有一个默认环境"));
                    }
                    defaultSeen |= isDefault;
                    if (envCode != null && !environmentCodes.add(envCode)) {
                        notes.add("环境编码重复，已跳过：" + envCode);
                    }
                    environments.add(new EnvEntry(file, envCode, envName, envDescription, isDefault, production));
                }
            }
        }

        List<HttpEntry> httpRules = new ArrayList<>();
        JsonNode httpNode = projectNode.get("httpRules");
        if (httpNode != null && !httpNode.isNull()) {
            if (!httpNode.isArray()) {
                errors.add(new ImportError("project.httpRules", null, "httpRules", "必须是数组"));
            } else {
                for (int i = 0; i < httpNode.size(); i++) {
                    HttpEntry entry = parseHttp(httpNode.get(i), "project.httpRules[" + i + "]",
                            environmentCodes, errors);
                    if (entry != null) {
                        httpRules.add(entry);
                    }
                }
            }
        }

        List<MethodEntry> methodRules = new ArrayList<>();
        JsonNode methodNode = projectNode.get("methodRules");
        if (methodNode != null && !methodNode.isNull()) {
            if (!methodNode.isArray()) {
                errors.add(new ImportError("project.methodRules", null, "methodRules", "必须是数组"));
            } else {
                for (int i = 0; i < methodNode.size(); i++) {
                    MethodEntry entry = parseMethod(methodNode.get(i), "project.methodRules[" + i + "]",
                            environmentCodes, errors);
                    if (entry != null) {
                        methodRules.add(entry);
                    }
                }
            }
        }

        List<TopicEntry> topics = new ArrayList<>();
        JsonNode topicsNode = projectNode.get("mqTopics");
        if (topicsNode != null && !topicsNode.isNull()) {
            if (!topicsNode.isArray()) {
                errors.add(new ImportError("project.mqTopics", null, "mqTopics", "必须是数组"));
            } else {
                for (int i = 0; i < topicsNode.size(); i++) {
                    TopicEntry entry = parseTopic(topicsNode.get(i), "project.mqTopics[" + i + "]",
                            environmentCodes, errors);
                    if (entry != null) {
                        topics.add(entry);
                    }
                }
            }
        }

        if (!errors.isEmpty()) {
            throw ImportException.validation("Import validation failed", errors);
        }
        return new ParsedProject(fileSchemaVersion, code, name, description, environments,
                httpRules, methodRules, topics, notes);
    }

    private HttpEntry parseHttp(JsonNode node, String file, Set<String> environmentCodes,
                                List<ImportError> errors) {
        if (node == null || !node.isObject()) {
            errors.add(new ImportError(file, null, "httpRule", "必须是对象"));
            return null;
        }
        String ruleName = requiredText(node, "name", file, null, 128, errors);
        String label = ruleName == null ? null : ruleName;
        String environment = requiredEnvironment(node, file, label, environmentCodes, errors);
        String path = requiredText(node, "path", file, label, 512, errors);
        String method = optionalText(node, "method", file, label, 16, errors);
        method = method == null || method.isBlank() ? "GET" : method.trim().toUpperCase(Locale.ROOT);
        if (!HTTP_METHODS.contains(method)) {
            errors.add(new ImportError(file, label, "method", "不支持的 HTTP 方法：" + method));
        }
        // Older packs have no targetHost: the rule stays server-side only, exactly as before.
        String targetHost = optionalText(node, "targetHost", file, label, 255, errors);
        try {
            targetHost = HttpRuleService.normalizeTargetHost(targetHost);
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, label, "targetHost", e.getMessage()));
            targetHost = null;
        }
        Map<String, String> matchHeaders = stringMap(node.get("matchHeaders"), file, label, "matchHeaders", errors);
        Map<String, String> matchQuery = stringMap(node.get("matchQuery"), file, label, "matchQuery", errors);
        String bodyMatchType = optionalText(node, "bodyMatchType", file, label, 16, errors);
        bodyMatchType = bodyMatchType == null || bodyMatchType.isBlank()
                ? "NONE" : bodyMatchType.trim().toUpperCase(Locale.ROOT);
        if (!BODY_MATCH_TYPES.contains(bodyMatchType)) {
            errors.add(new ImportError(file, label, "bodyMatchType", "必须是 NONE / EXACT / CONTAINS / JSON"));
            bodyMatchType = "NONE";
        }
        String bodyMatchValue = optionalText(node, "bodyMatchValue", file, label, 1024 * 1024, errors);
        if (!"NONE".equals(bodyMatchType)) {
            if (bodyMatchValue == null || bodyMatchValue.isBlank()) {
                errors.add(new ImportError(file, label, "bodyMatchValue",
                        "bodyMatchType 为 " + bodyMatchType + " 时不能为空"));
            } else if ("JSON".equals(bodyMatchType) && !isValidJson(bodyMatchValue)) {
                errors.add(new ImportError(file, label, "bodyMatchValue", "必须是合法 JSON"));
            }
        } else {
            bodyMatchValue = null;
        }
        int statusCode = intValue(node, "statusCode", 200, 100, 599, file, label, errors);
        String contentType = optionalText(node, "contentType", file, label, 128, errors);
        contentType = contentType == null || contentType.isBlank() ? "application/json" : contentType;
        String responseBody = optionalText(node, "responseBody", file, label, Integer.MAX_VALUE, errors);
        Map<String, List<String>> responseHeaders =
                listMap(node.get("responseHeaders"), file, label, "responseHeaders", errors);
        if (responseHeaders != null) {
            try {
                ResponseHeaderPolicy.validateAndSanitize(responseHeaders);
            } catch (IllegalArgumentException e) {
                errors.add(new ImportError(file, label, "responseHeaders", e.getMessage()));
            }
        }
        int delayMs = intValue(node, "delayMs", 0, 0, 60000, file, label, errors);
        int priority = intValue(node, "priority", 0, -9999, 9999, file, label, errors);
        boolean enabled = boolValue(node, "enabled", true, file, label, errors);
        String sourceIps = optionalIpSpec(node, "sourceIps", file, label, errors);
        List<BodyCondition> matchBody = parseMatchBody(node.get("matchBody"), file, label, errors);
        List<MatchCondition> matchConditions =
                parseMatchConditions(node.get("matchConditions"), file, label, errors);
        FaultInjection faultInjection = parseFault(node.get("faultInjection"), file, label, errors);
        ResponseSequence responseSequence =
                parseResponseSequence(node.get("responseSequence"), file, label, errors);
        return new HttpEntry(file, environment, ruleName, path, method, targetHost, matchHeaders, matchQuery,
                bodyMatchType, bodyMatchValue, responseHeaders, statusCode, contentType,
                responseBody == null ? "" : responseBody, delayMs, priority, enabled, sourceIps,
                matchBody, matchConditions, faultInjection, responseSequence);
    }

    /**
     * Optional 响应序列; older packs omit it and import as "no sequence". Parsed through the same
     * {@link ResponseSequenceSupport#normalize} the rule editor uses, so step limits (20 步 / 状态码 /
     * 延迟 / 权重 / 体积) fail the preview with a readable error instead of sneaking through.
     */
    private ResponseSequence parseResponseSequence(JsonNode node, String file, String label,
                                                   List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            errors.add(new ImportError(file, label, "responseSequence",
                    "必须是对象，例如 {\"mode\":\"loop\",\"steps\":[{\"responseBody\":\"1\"}]}"));
            return null;
        }
        try {
            return ResponseSequenceSupport.normalize(
                    objectMapper.convertValue(node, ResponseSequence.class));
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, label, "responseSequence", e.getMessage()));
            return null;
        }
    }

    /**
     * Optional 故障注入 object; older packs omit it. Anything unparseable is reported and dropped
     * rather than imported: a broken connection setting must never arrive by accident from a typo.
     */
    private FaultInjection parseFault(JsonNode node, String file, String label, List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            errors.add(new ImportError(file, label, "faultInjection", "必须是对象，例如 {\"mode\":\"reset\"}"));
            return null;
        }
        try {
            return FaultInjectionSupport.normalize(objectMapper.convertValue(node, FaultInjection.class));
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, label, "faultInjection", e.getMessage()));
            return null;
        }
    }

    /** Optional array of JSON field conditions; older packs simply omit it. */
    private List<BodyCondition> parseMatchBody(JsonNode node, String file, String label,
                                               List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        try {
            List<BodyCondition> raw = objectMapper.convertValue(node,
                    new TypeReference<List<BodyCondition>>() {
                    });
            return BodyConditionMatcher.normalize(raw);
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, label, "matchBody", e.getMessage()));
            return List.of();
        }
    }

    /** Stored matchBody JSON -> typed conditions; malformed rows export as "no conditions". */
    private List<BodyCondition> matchBodyOf(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<BodyCondition> conditions = objectMapper.readValue(json,
                    new TypeReference<List<BodyCondition>>() {
                    });
            return conditions == null ? List.of() : conditions;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Optional operator conditions; older packs omit the field entirely. */
    private List<MatchCondition> parseMatchConditions(JsonNode node, String file, String label,
                                                      List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        try {
            List<MatchCondition> raw = objectMapper.convertValue(node,
                    new TypeReference<List<MatchCondition>>() {
                    });
            return MatchConditionMatcher.normalize(raw);
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, label, "matchConditions", e.getMessage()));
            return List.of();
        }
    }

    /** Stored matchConditions JSON -> typed conditions; malformed rows export as "no conditions". */
    private List<MatchCondition> matchConditionsOf(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<MatchCondition> conditions = objectMapper.readValue(json,
                    new TypeReference<List<MatchCondition>>() {
                    });
            return conditions == null ? List.of() : conditions;
        } catch (Exception e) {
            return List.of();
        }
    }

    private MethodEntry parseMethod(JsonNode node, String file, Set<String> environmentCodes,
                                    List<ImportError> errors) {
        if (node == null || !node.isObject()) {
            errors.add(new ImportError(file, null, "methodRule", "必须是对象"));
            return null;
        }
        String className = requiredText(node, "className", file, null, 512, errors);
        String methodName = requiredText(node, "methodName", file, null, 256, errors);
        String label = (className == null ? "?" : className) + "#" + (methodName == null ? "?" : methodName);
        String environment = requiredEnvironment(node, file, label, environmentCodes, errors);
        String argMatchType = optionalText(node, "argMatchType", file, label, 16, errors);
        argMatchType = argMatchType == null || argMatchType.isBlank()
                ? "NONE" : argMatchType.trim().toUpperCase(Locale.ROOT);
        if (!ARG_MATCH_TYPES.contains(argMatchType)) {
            errors.add(new ImportError(file, label, "argMatchType", "必须是 NONE / EQUALS / CONTAINS / REGEX"));
            argMatchType = "NONE";
        }
        String argMatchValue = optionalText(node, "argMatchValue", file, label, 1024, errors);
        if (!"NONE".equals(argMatchType)) {
            if (argMatchValue == null || argMatchValue.isBlank()) {
                errors.add(new ImportError(file, label, "argMatchValue",
                        "argMatchType 为 " + argMatchType + " 时不能为空"));
            } else if ("REGEX".equals(argMatchType)) {
                try {
                    Pattern.compile(argMatchValue);
                } catch (PatternSyntaxException e) {
                    errors.add(new ImportError(file, label, "argMatchValue",
                            "正则不合法：" + e.getDescription()));
                }
            }
        } else {
            argMatchValue = null;
        }
        String returnJson = requiredText(node, "returnJson", file, label, Integer.MAX_VALUE, errors);
        if (returnJson != null && !isValidJson(returnJson)) {
            errors.add(new ImportError(file, label, "returnJson", "必须是合法 JSON"));
        }
        int priority = intValue(node, "priority", 0, -9999, 9999, file, label, errors);
        boolean enabled = boolValue(node, "enabled", true, file, label, errors);
        String targetIps = optionalIpSpec(node, "targetIps", file, label, errors);
        String targetAgentIds = normalizeAgentIds(
                optionalText(node, "targetAgentIds", file, label, 2048, errors));
        String sourceRaw = optionalText(node, "source", file, label, 16, errors);
        String source = null;
        if (sourceRaw != null && !sourceRaw.isBlank()) {
            source = sourceRaw.trim().toUpperCase(Locale.ROOT);
            if (!Set.of(AnnotationRuleService.SOURCE_MANUAL,
                    AnnotationRuleService.SOURCE_ANNOTATION).contains(source)) {
                errors.add(new ImportError(file, label, "source", "必须是 MANUAL / ANNOTATION"));
                source = null;
            }
        }
        String agentId = blankToNull(optionalText(node, "agentId", file, label, 128, errors));
        String paramTypes = blankToNull(optionalText(node, "paramTypes", file, label, 1024, errors));
        String methodSignature = blankToNull(optionalText(node, "methodSignature", file, label, 1536, errors));
        String returnType = blankToNull(optionalText(node, "returnType", file, label, 512, errors));
        String annotationState = blankToNull(optionalText(node, "annotationState", file, label, 16, errors));
        if (annotationState != null) {
            annotationState = annotationState.toUpperCase(Locale.ROOT);
            if (!Set.of(AnnotationRuleService.STATE_ACTIVE, AnnotationRuleService.STATE_ORPHANED,
                    AnnotationRuleService.STATE_CONFLICT).contains(annotationState)) {
                errors.add(new ImportError(file, label, "annotationState",
                        "必须是 ACTIVE / ORPHANED / CONFLICT"));
                annotationState = null;
            }
        }
        Boolean annotationConfirmed = optionalBool(node, "annotationConfirmed", file, label, errors);
        Boolean annotationValueProvided = optionalBool(node, "annotationValueProvided", file, label, errors);
        String annotationKey = blankToNull(optionalText(node, "annotationKey", file, label, 1024, errors));
        Instant lastReportedAt = optionalInstant(node, "lastReportedAt", file, label, errors);
        Instant orphanedAt = optionalInstant(node, "orphanedAt", file, label, errors);
        boolean hasOrigin = source != null || agentId != null || paramTypes != null
                || methodSignature != null || returnType != null || annotationState != null
                || annotationConfirmed != null || annotationValueProvided != null
                || annotationKey != null || lastReportedAt != null || orphanedAt != null;
        if (hasOrigin && source == null) {
            source = AnnotationRuleService.SOURCE_MANUAL;
        }
        return new MethodEntry(file, environment, className, methodName, argMatchType,
                argMatchValue, returnJson, priority, enabled, targetIps, targetAgentIds,
                source, agentId, paramTypes, methodSignature, returnType, annotationState,
                annotationConfirmed, annotationValueProvided, annotationKey,
                lastReportedAt, orphanedAt);
    }

    private TopicEntry parseTopic(JsonNode node, String file, Set<String> environmentCodes,
                                  List<ImportError> errors) {
        if (node == null || !node.isObject()) {
            errors.add(new ImportError(file, null, "mqTopic", "必须是对象"));
            return null;
        }
        String name = requiredText(node, "name", file, null, 128, errors);
        String description = optionalText(node, "description", file, name, 512, errors);
        List<MqRuleEntry> rules = new ArrayList<>();
        JsonNode rulesNode = node.get("rules");
        if (rulesNode != null && !rulesNode.isNull()) {
            if (!rulesNode.isArray()) {
                errors.add(new ImportError(file + ".rules", name, "rules", "必须是数组"));
            } else {
                for (int i = 0; i < rulesNode.size(); i++) {
                    MqRuleEntry entry = parseMqRule(rulesNode.get(i), file + ".rules[" + i + "]", name,
                            environmentCodes, errors);
                    if (entry != null) {
                        rules.add(entry);
                    }
                }
            }
        }
        return new TopicEntry(file, name, description, rules);
    }

    private MqRuleEntry parseMqRule(JsonNode node, String file, String topicName,
                                    Set<String> environmentCodes, List<ImportError> errors) {
        if (node == null || !node.isObject()) {
            errors.add(new ImportError(file, topicName, "mqRule", "必须是对象"));
            return null;
        }
        String name = requiredText(node, "name", file, topicName, 128, errors);
        String environment = optionalText(node, "environment", file, name, 128, errors);
        if (environment == null || environment.isBlank()) {
            // Packs written before environment scoping have no environment: default environment.
            environment = DEFAULT_ENV_CODE;
        } else {
            environment = environment.trim();
            if (!environmentCodes.contains(environment)) {
                errors.add(new ImportError(file, name, "environment",
                        "环境未在 project.environments 中声明：" + environment));
            }
        }
        String matchType = optionalText(node, "matchType", file, name, 16, errors);
        matchType = matchType == null || matchType.isBlank()
                ? "ANY" : matchType.trim().toUpperCase(Locale.ROOT);
        if (!MQ_MATCH_TYPES.contains(matchType)) {
            errors.add(new ImportError(file, name, "matchType", "必须是 ANY / CONTAINS / REGEX"));
            matchType = "ANY";
        }
        String matchValue = optionalText(node, "matchValue", file, name, 1024, errors);
        if (!"ANY".equals(matchType)) {
            if (matchValue == null || matchValue.isBlank()) {
                errors.add(new ImportError(file, name, "matchValue",
                        "matchType 为 " + matchType + " 时不能为空"));
            } else if ("REGEX".equals(matchType)) {
                try {
                    Pattern.compile(matchValue);
                } catch (PatternSyntaxException e) {
                    errors.add(new ImportError(file, name, "matchValue", "正则不合法：" + e.getDescription()));
                }
            }
        } else {
            matchValue = null;
        }
        String replyBody = requiredText(node, "replyBody", file, name, Integer.MAX_VALUE, errors);
        int delayMs = intValue(node, "delayMs", 0, 0, 60000, file, name, errors);
        boolean enabled = boolValue(node, "enabled", true, file, name, errors);
        return new MqRuleEntry(file, environment, name, matchType, matchValue, replyBody, delayMs, enabled);
    }

    private String requiredEnvironment(JsonNode node, String file, String rule,
                                       Set<String> environmentCodes, List<ImportError> errors) {
        String environment = requiredText(node, "environment", file, rule, 64, errors);
        if (environment != null && !environmentCodes.contains(environment)) {
            errors.add(new ImportError(file, rule, "environment",
                    "引用了文件中不存在的环境编码：" + environment));
        }
        return environment;
    }

    private String requiredCode(JsonNode node, String field, String file, String rule,
                                List<ImportError> errors) {
        String value = requiredText(node, field, file, rule, 64, errors);
        if (value != null && !CODE_PATTERN.matcher(value).matches()) {
            errors.add(new ImportError(file, rule, field, "只能包含字母、数字、下划线或短横线"));
        }
        return value;
    }

    private String requiredText(JsonNode node, String field, String file, String rule, int max,
                                List<ImportError> errors) {
        String value = optionalText(node, field, file, rule, max, errors);
        if (value == null || value.isBlank()) {
            errors.add(new ImportError(file, rule, field, "不能为空"));
            return null;
        }
        return value;
    }

    private String optionalIpSpec(JsonNode node, String field, String file, String rule,
                                  List<ImportError> errors) {
        String raw = optionalText(node, field, file, rule, 1024, errors);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return IpMatcher.normalize(raw);
        } catch (IllegalArgumentException e) {
            errors.add(new ImportError(file, rule, field, "不是合法的 IP/CIDR 列表：" + e.getMessage()));
            return null;
        }
    }

    private String normalizeAgentIds(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Set<String> ids = new LinkedHashSet<>();
        for (String part : raw.trim().split("[,\\s;]+")) {
            if (!part.isBlank()) {
                ids.add(part.trim());
            }
        }
        return ids.isEmpty() ? null : String.join(",", ids);
    }

    private String optionalText(JsonNode node, String field, String file, String rule, int max,
                                List<ImportError> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            errors.add(new ImportError(file, rule, field, "必须是字符串"));
            return null;
        }
        String text = value.asText();
        if (text.length() > max) {
            errors.add(new ImportError(file, rule, field, "长度不能超过 " + max + " 个字符"));
            return null;
        }
        return text;
    }

    private int intValue(JsonNode node, String field, int defaultValue, int min, int max,
                         String file, String rule, List<ImportError> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        if (!value.isInt() && !value.isLong()) {
            errors.add(new ImportError(file, rule, field, "必须是整数"));
            return defaultValue;
        }
        int result = value.asInt();
        if (result < min || result > max) {
            errors.add(new ImportError(file, rule, field, "必须在 " + min + " 到 " + max + " 之间"));
            return defaultValue;
        }
        return result;
    }

    private boolean boolValue(JsonNode node, String field, boolean defaultValue, String file,
                              String rule, List<ImportError> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return defaultValue;
        }
        if (!value.isBoolean()) {
            errors.add(new ImportError(file, rule, field, "必须是布尔值"));
            return defaultValue;
        }
        return value.asBoolean();
    }

    private Map<String, String> stringMap(JsonNode node, String file, String rule, String field,
                                          List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            errors.add(new ImportError(file, rule, field, "必须是 JSON 对象"));
            return null;
        }
        Map<String, String> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual() && !entry.getValue().isNull()) {
                errors.add(new ImportError(file, rule, field + "." + entry.getKey(), "值必须是字符串"));
            } else {
                result.put(entry.getKey(), entry.getValue().isNull() ? "" : entry.getValue().asText());
            }
        });
        return result.isEmpty() ? null : result;
    }

    private Map<String, List<String>> listMap(JsonNode node, String file, String rule, String field,
                                              List<ImportError> errors) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isObject()) {
            errors.add(new ImportError(file, rule, field, "必须是 JSON 对象"));
            return null;
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            List<String> values = new ArrayList<>();
            if (value.isArray()) {
                for (JsonNode item : value) {
                    if (!item.isTextual() && !item.isNull()) {
                        errors.add(new ImportError(file, rule, field + "." + entry.getKey(),
                                "数组元素必须是字符串"));
                    } else {
                        values.add(item.isNull() ? "" : item.asText());
                    }
                }
            } else if (value.isTextual() || value.isNull()) {
                values.add(value.isNull() ? "" : value.asText());
            } else {
                errors.add(new ImportError(file, rule, field + "." + entry.getKey(),
                        "必须是字符串或字符串数组"));
            }
            result.put(entry.getKey(), values);
        });
        return result.isEmpty() ? null : result;
    }

    private boolean isValidJson(String value) {
        try {
            objectMapper.readTree(value);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ------------------------------------------------------------- comparisons

    private String httpKey(HttpEntry entry) {
        return httpKey(entry.environment(), entry.name(), entry.method(), entry.path(), entry.targetHost());
    }

    private String httpKey(String environment, String name, String method, String path, String targetHost) {
        return String.valueOf(environment) + "|" + String.valueOf(name) + "|"
                + String.valueOf(method).toUpperCase(Locale.ROOT) + "|" + normalizePath(path)
                + "|" + String.valueOf(targetHost);
    }

    private String methodKey(MethodEntry entry) {
        return methodKey(entry.environment(), entry.className(), entry.methodName(),
                entry.argMatchType(), entry.argMatchValue(), entry.paramTypes());
    }

    private String methodKey(String environment, String className, String methodName,
                             String argMatchType, String argMatchValue, String paramTypes) {
        return environment + "|" + className + "|" + methodName + "|"
                + String.valueOf(argMatchType).toUpperCase(Locale.ROOT) + "|"
                + String.valueOf(argMatchValue) + "|" + (paramTypes == null ? "" : paramTypes.trim());
    }

    private String mqRuleKey(String environment, String name) {
        return String.valueOf(environment) + "|" + String.valueOf(name);
    }

    private String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String trimmed = path.trim();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    private boolean httpEquals(HttpEntry entry, HttpMockRule rule) {
        return Objects.equals(entry.name(), rule.getName())
                && normalizePath(entry.path()).equals(normalizePath(rule.getPath()))
                && entry.method().equalsIgnoreCase(rule.getMethod())
                && Objects.equals(entry.targetHost(), rule.getTargetHost())
                && mapEquals(entry.matchHeaders(), readStringMap(rule.getMatchHeaders()))
                && mapEquals(entry.matchQuery(), readStringMap(rule.getMatchQuery()))
                && Objects.equals(entry.bodyMatchType(), rule.getBodyMatchType())
                && Objects.equals(entry.bodyMatchValue(), rule.getBodyMatchValue())
                && mapListEquals(entry.responseHeaders(), rule.getResponseHeaders())
                && entry.statusCode() == rule.getStatusCode()
                && Objects.equals(entry.contentType(), rule.getContentType())
                && Objects.equals(entry.responseBody(), rule.getResponseBody())
                && entry.delayMs() == rule.getDelayMs()
                && entry.priority() == rule.getPriority()
                && entry.enabled() == rule.isEnabled()
                && ipSpecEquals(entry.sourceIps(), rule.getSourceIps())
                && Objects.equals(entry.matchBody() == null ? List.of() : entry.matchBody(),
                        matchBodyOf(rule.getMatchBody()))
                && Objects.equals(entry.matchConditions() == null ? List.of() : entry.matchConditions(),
                        matchConditionsOf(rule.getMatchConditions()))
                // A different 故障注入 is a real difference: without it the preview would claim the
                // rule is unchanged and skip the update that turns the fault on or off.
                && Objects.equals(entry.faultInjection(), rule.getFaultInjection())
                // Same for the 响应序列: an unchanged-looking single response may hide a
                // stateful sequence that the import has to create, update or clear.
                && Objects.equals(entry.responseSequence(), rule.getResponseSequence());
    }

    private boolean methodEquals(MethodEntry entry, MethodMockRule rule) {
        return Objects.equals(entry.className(), rule.getClassName())
                && Objects.equals(entry.methodName(), rule.getMethodName())
                && Objects.equals(entry.argMatchType(), rule.getArgMatchType())
                && Objects.equals(entry.argMatchValue(), rule.getArgMatchValue())
                && Objects.equals(entry.returnJson(), rule.getReturnJson())
                && entry.priority() == rule.getPriority()
                && entry.enabled() == rule.isEnabled()
                && ipSpecEquals(entry.targetIps(), rule.getTargetIps())
                && Objects.equals(entry.targetAgentIds(), normalizeAgentIds(rule.getTargetAgentIds()))
                && (entry.source() == null || originEquals(entry, rule));
    }

    private boolean originEquals(MethodEntry entry, MethodMockRule rule) {
        return Objects.equals(entry.source(), exportMethodSource(rule))
                && Objects.equals(entry.agentId(), blankToNull(rule.getAgentId()))
                && Objects.equals(entry.paramTypes(), blankToNull(rule.getParamTypes()))
                && Objects.equals(entry.methodSignature(), blankToNull(rule.getMethodSignature()))
                && Objects.equals(entry.returnType(), blankToNull(rule.getReturnType()))
                && Objects.equals(entry.annotationState(), blankToNull(rule.getAnnotationState()))
                && Objects.equals(entry.annotationConfirmed(), rule.getAnnotationConfirmed())
                && Objects.equals(entry.annotationValueProvided(), rule.getAnnotationValueProvided())
                && Objects.equals(entry.annotationKey(), blankToNull(rule.getAnnotationKey()))
                && Objects.equals(entry.lastReportedAt(), rule.getLastReportedAt())
                && Objects.equals(entry.orphanedAt(), rule.getOrphanedAt());
    }

    private boolean ipSpecEquals(String left, String right) {
        try {
            return Objects.equals(IpMatcher.normalize(left), IpMatcher.normalize(right));
        } catch (IllegalArgumentException e) {
            // Legacy rows may hold values that predate validation; compare them literally.
            return Objects.equals(left, right);
        }
    }

    private boolean mqRuleEquals(MqRuleEntry entry, MqRule rule) {
        return Objects.equals(entry.name(), rule.getName())
                && Objects.equals(entry.matchType(), rule.getMatchType())
                && Objects.equals(entry.matchValue(), rule.getMatchValue())
                && Objects.equals(entry.replyBody(), rule.getReplyBody())
                && entry.delayMs() == rule.getDelayMs()
                && entry.enabled() == rule.isEnabled();
    }

    private boolean mapEquals(Map<String, String> left, Map<String, String> right) {
        return normalizeStringMap(left).equals(normalizeStringMap(right));
    }

    private Map<String, String> normalizeStringMap(Map<String, String> value) {
        return value == null ? Map.of() : value;
    }

    private boolean mapListEquals(Map<String, List<String>> left, Map<String, List<String>> right) {
        Map<String, List<String>> a = left == null ? Map.of() : left;
        Map<String, List<String>> b = right == null ? Map.of() : right;
        return a.equals(b);
    }

    private Map<String, String> readStringMap(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, String>>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Map<String, List<String>> readListMap(Map<String, List<String>> value) {
        return value == null || value.isEmpty() ? null : value;
    }

    private String exportMethodSource(MethodMockRule rule) {
        return AnnotationRuleService.SOURCE_ANNOTATION.equals(rule.getSource())
                ? AnnotationRuleService.SOURCE_ANNOTATION
                : AnnotationRuleService.SOURCE_MANUAL;
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String formatInstant(Instant value) {
        return value == null ? null : value.toString();
    }

    private MethodRuleService.RuleOrigin originOf(MethodEntry entry) {
        if (entry.source() == null && entry.agentId() == null && entry.paramTypes() == null
                && entry.methodSignature() == null && entry.returnType() == null
                && entry.annotationState() == null && entry.annotationConfirmed() == null
                && entry.annotationValueProvided() == null && entry.annotationKey() == null
                && entry.lastReportedAt() == null && entry.orphanedAt() == null) {
            return null;
        }
        return new MethodRuleService.RuleOrigin(
                entry.source() == null ? AnnotationRuleService.SOURCE_MANUAL : entry.source(),
                entry.agentId(), entry.paramTypes(), entry.methodSignature(), entry.returnType(),
                entry.annotationState(), entry.annotationConfirmed(), entry.annotationValueProvided(),
                entry.annotationKey(), entry.lastReportedAt(), entry.orphanedAt());
    }

    private Boolean optionalBool(JsonNode node, String field, String file, String rule,
                                 List<ImportError> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isBoolean()) {
            errors.add(new ImportError(file, rule, field, "必须是布尔值"));
            return null;
        }
        return value.asBoolean();
    }

    private Instant optionalInstant(JsonNode node, String field, String file, String rule,
                                    List<ImportError> errors) {
        String text = optionalText(node, field, file, rule, 64, errors);
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.trim());
        } catch (Exception e) {
            errors.add(new ImportError(file, rule, field, "必须是 ISO-8601 时间"));
            return null;
        }
    }

    // ------------------------------------------------------------------ types

    enum Mode {
        MERGE, COPY;

        static Mode parse(String raw, boolean projectExists) {
            if (raw == null || raw.isBlank()) {
                return projectExists ? MERGE : COPY;
            }
            try {
                return Mode.valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("mode must be merge or copy");
            }
        }
    }

    enum Kind {
        CREATE, UPDATE, SKIP
    }

    record EnvEntry(String file, String code, String name, String description, boolean isDefault,
                    Boolean production) {
    }

    record HttpEntry(String file, String environment, String name, String path, String method,
                     String targetHost,
                     Map<String, String> matchHeaders, Map<String, String> matchQuery,
                     String bodyMatchType, String bodyMatchValue,
                     Map<String, List<String>> responseHeaders, int statusCode, String contentType,
                     String responseBody, int delayMs, int priority, boolean enabled,
                     String sourceIps, List<BodyCondition> matchBody,
                     List<MatchCondition> matchConditions, FaultInjection faultInjection,
                     ResponseSequence responseSequence) {
    }

    record MethodEntry(String file, String environment, String className, String methodName,
                       String argMatchType, String argMatchValue, String returnJson,
                       int priority, boolean enabled, String targetIps, String targetAgentIds,
                       String source, String agentId, String paramTypes, String methodSignature,
                       String returnType, String annotationState, Boolean annotationConfirmed,
                       Boolean annotationValueProvided, String annotationKey,
                       Instant lastReportedAt, Instant orphanedAt) {
    }

    record MqRuleEntry(String file, String environment, String name, String matchType, String matchValue,
                       String replyBody, int delayMs, boolean enabled) {
    }

    record TopicEntry(String file, String name, String description, List<MqRuleEntry> rules) {
    }

    record ParsedProject(int schemaVersion, String code, String name, String description,
                         List<EnvEntry> environments,
                         List<HttpEntry> httpRules, List<MethodEntry> methodRules,
                         List<TopicEntry> topics, List<String> notes) {
    }

    record EnvAction(EnvEntry entry, Environment existing, Kind kind) {
    }

    record HttpAction(HttpEntry entry, HttpMockRule existing, Kind kind) {
    }

    record MethodAction(MethodEntry entry, MethodMockRule existing, Kind kind) {
    }

    record TopicAction(TopicEntry entry, MqTopic existing, Kind kind) {
    }

    record MqRuleAction(TopicEntry topic, MqRuleEntry entry, MqRule existing, Kind kind) {
    }

    record Simulation(List<EnvAction> environments, List<HttpAction> httpRules,
                      List<MethodAction> methodRules, List<TopicAction> topics,
                      List<MqRuleAction> mqRules) {
    }
}
