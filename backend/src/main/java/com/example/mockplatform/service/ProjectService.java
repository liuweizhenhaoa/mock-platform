package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.EnvironmentRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;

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

    public ProjectService(ProjectRepository projectRepository,
                          EnvironmentRepository environmentRepository,
                          HttpMockRuleRepository httpMockRuleRepository,
                          MethodMockRuleRepository methodMockRuleRepository,
                          MqTopicRepository mqTopicRepository,
                          MqRuleRepository mqRuleRepository,
                          MqMessageRepository mqMessageRepository,
                          CacheEntryRepository cacheEntryRepository,
                          InvocationLogRepository invocationLogRepository,
                          AgentStatusRepository agentStatusRepository) {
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
    }

    @Transactional(readOnly = true)
    public List<Project> list() {
        return projectRepository.findAll();
    }

    @Transactional(readOnly = true)
    public List<Project> listByOwner(String owner) {
        return projectRepository.findByOwnerOrderByIdAsc(owner);
    }

    @Transactional(readOnly = true)
    public Project get(Long id) {
        return projectRepository.findById(id)
                .orElseThrow(() -> new NotFoundException("Project " + id + " not found"));
    }

    @Transactional
    public Project create(ProjectRequest request) {
        return create(request, "admin");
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
        return projectRepository.save(project);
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
        environmentRepository.deleteByProjectId(id);
        httpMockRuleRepository.deleteByProjectId(id);
        methodMockRuleRepository.deleteByProjectId(id);
        cacheEntryRepository.deleteByProjectId(id);
        invocationLogRepository.deleteByProjectId(id);
        agentStatusRepository.deleteByProjectId(id);
        projectRepository.delete(project);
    }

    @Transactional(readOnly = true)
    public List<Environment> listEnvironments(Long projectId) {
        get(projectId);
        return environmentRepository.findByProjectIdOrderByIdAsc(projectId);
    }

    @Transactional
    public Environment createEnvironment(Long projectId, EnvironmentRequest request) {
        get(projectId);
        if (environmentRepository.existsByProjectIdAndCode(projectId, request.code())) {
            throw new IllegalArgumentException("Environment code '" + request.code() + "' already exists in project");
        }
        Environment environment = new Environment();
        environment.setProjectId(projectId);
        environment.setCode(request.code());
        environment.setName(request.name());
        return environmentRepository.save(environment);
    }

    @Transactional
    public void deleteEnvironment(Long environmentId) {
        Environment environment = environmentRepository.findById(environmentId)
                .orElseThrow(() -> new NotFoundException("Environment " + environmentId + " not found"));
        environmentRepository.delete(environment);
    }
}
