package com.example.mockplatform.config;

import com.example.mockplatform.dto.*;
import com.example.mockplatform.entity.Auditable;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.CacheEntryRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

@Component
public class DataSeeder implements ApplicationRunner {

    private static final String LEGACY_ACTOR = "admin";

    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final CacheService cacheService;
    private final HttpMockRuleRepository httpMockRuleRepository;
    private final MethodMockRuleRepository methodMockRuleRepository;
    private final MqTopicRepository mqTopicRepository;
    private final MqRuleRepository mqRuleRepository;
    private final CacheEntryRepository cacheEntryRepository;

    public DataSeeder(ProjectRepository projectRepository,
                      ProjectService projectService,
                      HttpRuleService httpRuleService,
                      MethodRuleService methodRuleService,
                      MqService mqService,
                      CacheService cacheService,
                      HttpMockRuleRepository httpMockRuleRepository,
                      MethodMockRuleRepository methodMockRuleRepository,
                      MqTopicRepository mqTopicRepository,
                      MqRuleRepository mqRuleRepository,
                      CacheEntryRepository cacheEntryRepository) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.cacheService = cacheService;
        this.httpMockRuleRepository = httpMockRuleRepository;
        this.methodMockRuleRepository = methodMockRuleRepository;
        this.mqTopicRepository = mqTopicRepository;
        this.mqRuleRepository = mqRuleRepository;
        this.cacheEntryRepository = cacheEntryRepository;
    }

    @Override
    public void run(ApplicationArguments args) {
        // Seed and backfill as the legacy owner so auth-mode data keeps a real username.
        // No-login deployments must seed under their fixed local identity through the same
        // audit resolver; the field shape is unchanged.
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(LEGACY_ACTOR, "system",
                        List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        try {
            if (!projectRepository.existsByCode("DEMO")) {
                seedDemoProject();
            }
            backfillOwnership();
            backfillAudit();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void backfillOwnership() {
        for (Project project : projectRepository.findAll()) {
            boolean changed = false;
            if (project.getOwner() == null || project.getOwner().isBlank()) {
                project.setOwner(LEGACY_ACTOR);
                changed = true;
            }
            if (project.getAgentToken() == null || project.getAgentToken().isBlank()) {
                project.setAgentToken(ProjectService.newAgentToken());
                changed = true;
            }
            if (project.getMockToken() == null || project.getMockToken().isBlank()) {
                project.setMockToken(ProjectService.newMockToken());
                changed = true;
            }
            if (project.getCreatedBy() == null || project.getCreatedBy().isBlank()) {
                project.setCreatedBy(LEGACY_ACTOR);
                changed = true;
            }
            if (project.getUpdatedBy() == null || project.getUpdatedBy().isBlank()) {
                project.setUpdatedBy(LEGACY_ACTOR);
                changed = true;
            }
            if (changed) {
                projectRepository.save(project);
            }
        }
    }

    private void backfillAudit() {
        backfillAuditColumns(httpMockRuleRepository.findAll(), httpMockRuleRepository::saveAll);
        backfillAuditColumns(methodMockRuleRepository.findAll(), methodMockRuleRepository::saveAll);
        backfillAuditColumns(mqTopicRepository.findAll(), mqTopicRepository::saveAll);
        backfillAuditColumns(mqRuleRepository.findAll(), mqRuleRepository::saveAll);
        backfillAuditColumns(cacheEntryRepository.findAll(), cacheEntryRepository::saveAll);
    }

    private <T extends Auditable> void backfillAuditColumns(List<T> items, Consumer<List<T>> saver) {
        List<T> changed = new ArrayList<>();
        for (T item : items) {
            boolean dirty = false;
            if (item.getCreatedBy() == null || item.getCreatedBy().isBlank()) {
                item.setCreatedBy(LEGACY_ACTOR);
                dirty = true;
            }
            if (item.getUpdatedBy() == null || item.getUpdatedBy().isBlank()) {
                item.setUpdatedBy(LEGACY_ACTOR);
                dirty = true;
            }
            if (dirty) {
                changed.add(item);
            }
        }
        if (!changed.isEmpty()) {
            saver.accept(changed);
        }
    }

    private void seedDemoProject() {
        Project project = projectService.create(new ProjectRequest(
                "DEMO", "Demo project", "Seeded project used by the verification scripts"), "admin");
        // Every project is created with a default environment; seeded rules live there so the
        // zero-header demo path keeps working.
        Environment env = projectService.ensureDefaultEnvironment(project.getId());
        projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development", "Seeded non-default environment"));

        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "Demo user by id",
                "/api/users/1",
                "GET",
                null,
                null,
                "NONE",
                null,
                200,
                "application/json",
                "{\"id\":1,\"name\":\"Mocked Alice\",\"source\":\"http-mock\"}",
                null,
                20,
                10,
                true,
                env.getId(),
                null,
                true));

        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "Demo search with query match",
                "/api/search",
                "GET",
                null,
                Map.of("keyword", "mock"),
                "NONE",
                null,
                200,
                "application/json",
                "{\"total\":1,\"items\":[{\"id\":1,\"name\":\"Mocked result\"}]}",
                null,
                0,
                5,
                true,
                env.getId(),
                null,
                true));

        methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.example.demo.UserService",
                "getUser",
                "CONTAINS",
                "1",
                "{\"id\":\"1\",\"name\":\"Mocked Alice\",\"age\":18}",
                10,
                true,
                env.getId(),
                null,
                null,
                true));

        methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.example.demo.DemoUtils",
                "greeting",
                "EQUALS",
                "agent",
                "\"Hello from mock platform\"",
                9,
                true,
                env.getId(),
                null,
                null,
                true));

        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest(
                "demo-topic", "Seeded demo topic with auto reply"));
        mqService.createRule(topic.getId(), new MqRuleRequest(
                "Auto ack",
                "ANY",
                null,
                "{\"ack\":true,\"source\":\"mock-mq\"}",
                0,
                true,
                null,
                true));

        cacheService.set(project.getId(), new CacheSetRequest("demo:key", "hello-cache", 0));
    }
}
