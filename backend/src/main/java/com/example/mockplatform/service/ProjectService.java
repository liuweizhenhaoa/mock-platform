package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.EnvironmentUpdateRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.repository.*;
import com.example.mockplatform.security.AccessControlService;
import com.example.mockplatform.security.AuditSupport;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ProjectService {

    private static final SecureRandom TOKEN_RANDOM = new SecureRandom();

    private final ProjectRepository projectRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository httpMockRuleRepository;
    private final MethodMockRuleRepository methodMockRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final MqMessageRepository mqMessageRepository;
    private final CacheEntryRepository cacheEntryRepository;
    private final InvocationLogRepository invocationLogRepository;
    private final AgentStatusRepository agentStatusRepository;
    private final ActivityEventRepository activityEventRepository;
    private final RuleVersionRepository ruleVersionRepository;
    private final RecycleBinItemRepository recycleBinItemRepository;
    private final RuleTemplateRepository ruleTemplateRepository;
    private final RuleTemplateVersionRepository ruleTemplateVersionRepository;
    private final ProjectMemberRepository projectMemberRepository;
    private final EnvironmentMemberRepository environmentMemberRepository;

    public ProjectService(ProjectRepository projectRepository,
                          EnvironmentRepository environmentRepository,
                          HttpMockRuleRepository httpMockRuleRepository,
                          MethodMockRuleRepository methodMockRuleRepository,
                          MqTopicRepository mqTopicRepository,
                          MqRuleRepository mqRuleRepository,
                          MqMessageRepository mqMessageRepository,
                          CacheEntryRepository cacheEntryRepository,
                          InvocationLogRepository invocationLogRepository,
                          AgentStatusRepository agentStatusRepository,
                          ActivityEventRepository activityEventRepository,
                          RuleVersionRepository ruleVersionRepository,
                          RecycleBinItemRepository recycleBinItemRepository,
                          RuleTemplateRepository ruleTemplateRepository,
                          RuleTemplateVersionRepository ruleTemplateVersionRepository,
                          ProjectMemberRepository projectMemberRepository,
                          EnvironmentMemberRepository environmentMemberRepository) {
        this.projectRepository = projectRepository;
        this.environmentRepository = environmentRepository;
        this.httpMockRuleRepository = httpMockRuleRepository;
        this.methodMockRuleRepository = methodMockRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.mqMessageRepository = mqMessageRepository;
        this.cacheEntryRepository = cacheEntryRepository;
        this.invocationLogRepository = invocationLogRepository;
        this.agentStatusRepository = agentStatusRepository;
        this.activityEventRepository = activityEventRepository;
        this.ruleVersionRepository = ruleVersionRepository;
        this.recycleBinItemRepository = recycleBinItemRepository;
        this.ruleTemplateRepository = ruleTemplateRepository;
        this.ruleTemplateVersionRepository = ruleTemplateVersionRepository;
        this.projectMemberRepository = projectMemberRepository;
        this.environmentMemberRepository = environmentMemberRepository;
    }

    @Transactional(readOnly = true)
    public List<Project> list() {
        return projectRepository.findAll();
    }

    @Transactional(readOnly = true)
    public List<Project> listByOwner(String owner) {
        return projectRepository.findByOwnerOrderByIdAsc(owner);
    }

    /**
     * Projects the user can see: owned plus explicitly shared. The caller decides whether an
     * ADMIN should bypass this (cross-project read/write is an ADMIN decision, not ownership).
     */
    @Transactional(readOnly = true)
    public List<Project> listByOwnerOrMember(String username) {
        Set<Long> memberProjectIds = projectMemberRepository.findByUsernameOrderByProjectIdAsc(username)
                .stream()
                .map(ProjectMember::getProjectId)
                .collect(Collectors.toSet());
        return projectRepository.findAll().stream()
                .filter(project -> username.equals(project.getOwner())
                        || memberProjectIds.contains(project.getId()))
                .sorted((left, right) -> left.getId().compareTo(right.getId()))
                .toList();
    }

    @Transactional(readOnly = true)
    public Project get(Long id) {
        return projectRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Project " + id + " not found"));
    }

    @Transactional
    public Project create(ProjectRequest request) {
        return create(request, AuditSupport.currentActor());
    }

    @Transactional
    public Project create(ProjectRequest request, String owner) {
        if (projectRepository.existsByCode(request.code())) {
            throw new IllegalArgumentException("Project code '" + request.code() + "' already exists");
        }
        Project project = new Project();
        project.setCode(request.code());
        project.setName(request.name());
        project.setDescription(request.description());
        project.setOwner(owner);
        project.setAgentToken(newAgentToken());
        project.setMockToken(newMockToken());
        Project saved = projectRepository.save(project);
        // The owner row makes membership management a single canonical list; Project.owner stays
        // authoritative for ownership transfer.
        ProjectMember ownerMember = new ProjectMember();
        ownerMember.setProjectId(saved.getId());
        ownerMember.setUsername(owner);
        ownerMember.setRole(ProjectMember.ROLE_OWNER);
        projectMemberRepository.save(ownerMember);
        // Every project always has exactly one default environment. It is the resolution target
        // when a request omits X-Mock-Env and it cannot be deleted.
        createDefaultEnvironment(saved.getId());
        return saved;
    }

    public static String newAgentToken() {
        byte[] bytes = new byte[32];
        TOKEN_RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    public static String newMockToken() {
        return newAgentToken();
    }

    @Transactional
    public Project rotateAgentToken(Long id) {
        Project project = get(id);
        project.setAgentToken(newAgentToken());
        project.setAgentTokenDisabled(false);
        return projectRepository.save(project);
    }

    @Transactional
    public Project disableAgentToken(Long id) {
        Project project = get(id);
        project.setAgentTokenDisabled(true);
        return projectRepository.save(project);
    }

    @Transactional
    public Project enableAgentToken(Long id) {
        Project project = get(id);
        project.setAgentTokenDisabled(false);
        return projectRepository.save(project);
    }

    @Transactional
    public Project update(Long id, ProjectRequest request) {
        Project project = get(id);
        if (!project.getCode().equals(request.code()) && projectRepository.existsByCode(request.code())) {
            throw new IllegalArgumentException("Project code '" + request.code() + "' already exists");
        }
        project.setCode(request.code());
        project.setName(request.name());
        project.setDescription(request.description());
        return projectRepository.save(project);
    }

    @Transactional
    public void delete(Long id) {
        Project project = get(id);
        List<Long> topicIds = mqTopicRepository.findByProjectIdOrderByIdAsc(id).stream()
                .map(t -> t.getId()).toList();
        topicIds.forEach(topicId -> {
            mqRuleRepository.deleteByTopicId(topicId);
            mqMessageRepository.deleteByTopicId(topicId);
        });
        mqTopicRepository.deleteByProjectId(id);
        List<Long> environmentIds = environmentRepository.findByProjectIdOrderByIdAsc(id).stream()
                .map(Environment::getId).toList();
        if (!environmentIds.isEmpty()) {
            environmentMemberRepository.deleteByEnvironmentIdIn(environmentIds);
        }
        projectMemberRepository.deleteByProjectId(id);
        environmentRepository.deleteByProjectId(id);
        httpMockRuleRepository.deleteByProjectId(id);
        methodMockRuleRepository.deleteByProjectId(id);
        cacheEntryRepository.deleteByProjectId(id);
        invocationLogRepository.deleteByProjectId(id);
        agentStatusRepository.deleteByProjectId(id);
        activityEventRepository.deleteByProjectId(id);
        ruleVersionRepository.deleteByProjectId(id);
        recycleBinItemRepository.deleteByProjectId(id);
        ruleTemplateVersionRepository.deleteByProjectId(id);
        ruleTemplateRepository.deleteByProjectId(id);
        projectRepository.delete(project);
    }

    @Transactional
    public Project updateWebhook(Long id, String webhookUrl) {
        Project project = get(id);
        if (webhookUrl != null && !webhookUrl.isBlank()) {
            String trimmed = webhookUrl.trim();
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                throw new IllegalArgumentException("Webhook URL must start with http:// or https://");
            }
            if (trimmed.length() > 1024) {
                throw new IllegalArgumentException("Webhook URL must be at most 1024 characters");
            }
            project.setWebhookUrl(trimmed);
        } else {
            project.setWebhookUrl(null);
        }
        return projectRepository.save(project);
    }

    @Transactional(readOnly = true)
    public List<Environment> listEnvironments(Long projectId) {
        get(projectId);
        return environmentRepository.findByProjectIdOrderByIdAsc(projectId);
    }

    /**
     * Returns the project's default environment, creating it for legacy projects that predate
     * environment defaults.
     */
    @Transactional
    public Environment ensureDefaultEnvironment(Long projectId) {
        List<Environment> environments = environmentRepository.findByProjectIdOrderByIdAsc(projectId);
        for (Environment environment : environments) {
            if (environment.isDefault()) {
                return ensureEnvironmentTokens(environment)
                        ? environmentRepository.save(environment) : environment;
            }
        }
        if (environments.isEmpty()) {
            return createDefaultEnvironment(projectId);
        }
        // Legacy project: the oldest environment becomes the default.
        Environment environment = environments.get(0);
        environment.setDefault(true);
        if (environment.getUpdatedAt() == null) {
            environment.setUpdatedAt(java.time.Instant.now());
        }
        ensureEnvironmentTokens(environment);
        return environmentRepository.save(environment);
    }

    /**
     * One-time (and idempotent) migration for environments created before per-environment tokens.
     * Runs at startup so a legacy database never exposes a token-less environment.
     */
    @Transactional
    public void backfillEnvironmentTokens() {
        for (Environment environment : environmentRepository.findAll()) {
            if (ensureEnvironmentTokens(environment)) {
                environmentRepository.save(environment);
            }
        }
    }

    /** Fills any missing environment credential; returns true when the row must be saved. */
    private boolean ensureEnvironmentTokens(Environment environment) {
        boolean changed = false;
        if (environment.getMockToken() == null || environment.getMockToken().isBlank()) {
            environment.setMockToken(newMockToken());
            environment.setMockTokenDisabled(false);
            environment.setMockTokenUpdatedAt(java.time.Instant.now());
            changed = true;
        }
        if (environment.getAgentToken() == null || environment.getAgentToken().isBlank()) {
            environment.setAgentToken(newAgentToken());
            environment.setAgentTokenDisabled(false);
            environment.setAgentTokenUpdatedAt(java.time.Instant.now());
            changed = true;
        }
        return changed;
    }

    @Transactional
    public Environment rotateEnvironmentMockToken(Environment environment) {
        environment.setMockToken(newMockToken());
        environment.setMockTokenDisabled(false);
        environment.setMockTokenUpdatedAt(java.time.Instant.now());
        return environmentRepository.save(environment);
    }

    @Transactional
    public Environment revokeEnvironmentMockToken(Environment environment) {
        if (environment.getMockToken() == null || environment.getMockToken().isBlank()) {
            environment.setMockToken(newMockToken());
        }
        environment.setMockTokenDisabled(true);
        environment.setMockTokenUpdatedAt(java.time.Instant.now());
        return environmentRepository.save(environment);
    }

    @Transactional
    public Environment rotateEnvironmentAgentToken(Environment environment) {
        environment.setAgentToken(newAgentToken());
        environment.setAgentTokenDisabled(false);
        environment.setAgentTokenUpdatedAt(java.time.Instant.now());
        return environmentRepository.save(environment);
    }

    @Transactional
    public Environment revokeEnvironmentAgentToken(Environment environment) {
        if (environment.getAgentToken() == null || environment.getAgentToken().isBlank()) {
            environment.setAgentToken(newAgentToken());
        }
        environment.setAgentTokenDisabled(true);
        environment.setAgentTokenUpdatedAt(java.time.Instant.now());
        return environmentRepository.save(environment);
    }

    @Transactional(readOnly = true)
    public Environment getDefaultEnvironment(Long projectId) {
        return environmentRepository.findByProjectIdAndIsDefaultTrue(projectId).stream()
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Project " + projectId + " has no default environment"));
    }

    /**
     * Resolves the environment a request targets. A blank/missing code selects the project
     * default; an explicit but unknown code fails instead of silently falling back.
     */
    @Transactional
    public Environment resolveEnvironment(Long projectId, String requestedCode) {
        String code = requestedCode == null ? null : requestedCode.trim();
        if (code == null || code.isEmpty()) {
            return ensureDefaultEnvironment(projectId);
        }
        return environmentRepository.findByProjectIdAndCode(projectId, code)
                .orElseThrow(() -> new NotFoundException(
                        "Environment code '" + code + "' not found in project " + projectId));
    }

    /**
     * Rule writes may only reference an environment of the same project.
     */
    @Transactional(readOnly = true)
    public Environment requireProjectEnvironment(Long projectId, Long environmentId) {
        if (environmentId == null) {
            throw new IllegalArgumentException("environmentId is required");
        }
        Environment environment = getEnvironment(environmentId);
        if (!projectId.equals(environment.getProjectId())) {
            throw new IllegalArgumentException(
                    "Environment " + environmentId + " does not belong to project " + projectId);
        }
        return environment;
    }

    @Transactional(readOnly = true)
    public java.util.Optional<Environment> findEnvironment(Long projectId, String code) {
        return environmentRepository.findByProjectIdAndCode(projectId, code);
    }

    /**
     * Idempotently ensures the caller's personal {@code dev-{user}} environment exists. It is
     * PRIVATE: visible to its owner and the project owner, never grantable to other members.
     */
    @Transactional
    public Environment ensurePersonalEnvironment(Project project, String username) {
        return environmentRepository
                .findFirstByProjectIdAndOwnerAndVisibility(project.getId(), username,
                        AccessControlService.VISIBILITY_PRIVATE)
                .orElseGet(() -> {
                    String base = "dev-" + slug(username);
                    String code = base;
                    int suffix = 2;
                    while (environmentRepository.existsByProjectIdAndCode(project.getId(), code)) {
                        code = base + "-" + suffix;
                        suffix++;
                    }
                    Environment environment = new Environment();
                    environment.setProjectId(project.getId());
                    environment.setCode(code);
                    environment.setName("个人环境 · " + username);
                    environment.setDescription("仅本人与项目 owner 可见；不可授权给其他成员");
                    environment.setDefault(false);
                    environment.setOwner(username);
                    environment.setVisibility(AccessControlService.VISIBILITY_PRIVATE);
                    ensureEnvironmentTokens(environment);
                    return environmentRepository.save(environment);
                });
    }

    static String slug(String username) {
        String value = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        value = value.replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (value.isEmpty()) {
            value = "user";
        }
        return value.length() > 40 ? value.substring(0, 40) : value;
    }

    @Transactional
    public Environment createEnvironment(Long projectId, EnvironmentRequest request) {        get(projectId);
        String code = request.code().trim();
        if (environmentRepository.existsByProjectIdAndCode(projectId, code)) {
            throw new IllegalArgumentException("Environment code '" + code + "' already exists in project");
        }
        Environment environment = new Environment();
        environment.setProjectId(projectId);
        environment.setCode(code);
        environment.setName(request.name().trim());
        environment.setDescription(request.description());
        environment.setDefault(false);
        environment.setOwner(AuditSupport.currentActor());
        environment.setVisibility(AccessControlService.VISIBILITY_SHARED);
        ensureEnvironmentTokens(environment);
        return environmentRepository.save(environment);
    }

    /**
     * Updates mutable fields only. The code is intentionally immutable because it is the value
     * clients send in X-Mock-Env and logs/rules may reference it.
     */
    @Transactional
    public Environment updateEnvironment(Long environmentId, EnvironmentUpdateRequest request) {
        Environment environment = getEnvironment(environmentId);
        environment.setName(request.name().trim());
        environment.setDescription(request.description());
        return environmentRepository.save(environment);
    }

    @Transactional
    public Environment setDefaultEnvironment(Long environmentId) {
        Environment environment = getEnvironment(environmentId);
        if (environment.isDefault()) {
            return environment;
        }
        List<Environment> environments = environmentRepository.findByProjectIdOrderByIdAsc(environment.getProjectId());
        for (Environment item : environments) {
            if (item.isDefault()) {
                item.setDefault(false);
                environmentRepository.save(item);
            }
        }
        environment.setDefault(true);
        return environmentRepository.save(environment);
    }

    @Transactional
    public void deleteEnvironment(Long environmentId) {
        Environment environment = getEnvironment(environmentId);
        if (environment.isDefault()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Default environment '" + environment.getCode() + "' cannot be deleted");
        }
        long httpRules = httpMockRuleRepository.countByEnvironmentId(environmentId);
        long methodRules = methodMockRuleRepository.countByEnvironmentId(environmentId);
        long mqRules = mqRuleRepository.countByEnvironmentId(environmentId);
        long cacheEntries = cacheEntryRepository.countByEnvironmentId(environmentId);
        if (httpRules > 0 || methodRules > 0 || mqRules > 0 || cacheEntries > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Environment '" + environment.getCode() + "' is referenced by "
                            + httpRules + " HTTP rule(s) and " + methodRules + " method rule(s), "
                            + mqRules + " MQ rule(s) and " + cacheEntries + " cache key(s); "
                            + "move or delete them first");
        }
        environmentMemberRepository.deleteByEnvironmentId(environmentId);
        environmentRepository.delete(environment);
    }

    private Environment getEnvironment(Long environmentId) {
        return environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
    }

    private Environment createDefaultEnvironment(Long projectId) {
        Environment environment = new Environment();
        environment.setProjectId(projectId);
        environment.setCode("default");
        environment.setName("默认环境");
        environment.setDescription("未指定 X-Mock-Env 时使用；不可删除");
        environment.setDefault(true);
        environment.setVisibility(AccessControlService.VISIBILITY_SHARED);
        environment.setOwner(projectRepository.findById(projectId).map(Project::getOwner).orElse(null));
        ensureEnvironmentTokens(environment);
        return environmentRepository.save(environment);
    }
}
