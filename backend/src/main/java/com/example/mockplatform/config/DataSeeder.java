package com.example.mockplatform.config;

import com.example.mockplatform.dto.*;
import com.example.mockplatform.entity.Auditable;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.entity.ProjectMember;
import com.example.mockplatform.repository.CacheEntryRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MethodMockRuleRepository;
import com.example.mockplatform.repository.MqRuleRepository;
import com.example.mockplatform.repository.MqTopicRepository;
import com.example.mockplatform.repository.ProjectMemberRepository;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.security.AuthMode;
import com.example.mockplatform.service.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

@Slf4j
@Component
public class DataSeeder implements ApplicationRunner {

    private final ProjectRepository projectRepository;
    private final ProjectMemberRepository projectMemberRepository;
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
    private final AuthMode authMode;
    private final String adminUsername;
    private final StartupLock startupLock;
    private final StartupReadiness startupReadiness;

    public DataSeeder(ProjectRepository projectRepository,
                      ProjectMemberRepository projectMemberRepository,
                      ProjectService projectService,
                      HttpRuleService httpRuleService,
                      MethodRuleService methodRuleService,
                      MqService mqService,
                      CacheService cacheService,
                      HttpMockRuleRepository httpMockRuleRepository,
                      MethodMockRuleRepository methodMockRuleRepository,
                      MqTopicRepository mqTopicRepository,
                      MqRuleRepository mqRuleRepository,
                      CacheEntryRepository cacheEntryRepository,
                      AuthMode authMode,
                      @Value("${MOCK_ADMIN_USER:admin}") String adminUsername,
                      StartupLock startupLock,
                      StartupReadiness startupReadiness) {
        this.projectRepository = projectRepository;
        this.projectMemberRepository = projectMemberRepository;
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
        this.authMode = authMode;
        this.adminUsername = adminUsername;
        this.startupLock = startupLock;
        this.startupReadiness = startupReadiness;
    }

    @Override
    public void run(ApplicationArguments args) {
        startupReadiness.markSeeding();
        startupLock.withLock("demo-seed", this::seedAndBackfill);
        startupReadiness.markReady();
        log.info("Startup readiness: migrations and seeding complete");
    }

    private void seedAndBackfill() {
        // Seeding happens outside a request. Pin the identity explicitly so audit fields and
        // ownership never fall back to null: "local" in local mode, the admin when auth is on.
        String actor = authMode.isLocalMode() ? AuthMode.LOCAL_USERNAME : adminUsername;
        SecurityContext previous = SecurityContextHolder.getContext();
        try {
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
            SecurityContextHolder.setContext(context);

            if (!projectRepository.existsByCode("DEMO")) {
                try {
                    seedDemoProject(actor);
                } catch (DataIntegrityViolationException e) {
                    // Safety net for a concurrent old-version instance that does not take the
                    // shared startup lock. Only continue when the DEMO project really exists and
                    // the conflict is about the project unique key; rethrow anything else.
                    if (!projectRepository.existsByCode("DEMO") || !isDemoProjectConflict(e)) {
                        throw e;
                    }
                    log.info("DEMO was seeded by another instance; continuing with backfills");
                }
            }
            backfillOwnership(actor);
            backfillMemberships();
            backfillAudit(actor);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private boolean isDemoProjectConflict(DataIntegrityViolationException e) {
        Throwable cursor = e;
        while (cursor != null) {
            String message = cursor.getMessage();
            if (message != null) {
                String normalized = message.toLowerCase(java.util.Locale.ROOT);
                if (normalized.contains("project")
                        && (normalized.contains("uk_project_code")
                        || normalized.contains("duplicate")
                        || normalized.contains("unique"))) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void backfillOwnership(String actor) {
        for (Project project : projectRepository.findAll()) {
            boolean changed = false;
            if (project.getOwner() == null || project.getOwner().isBlank()) {
                project.setOwner(actor);
                changed = true;
            }
            if (project.getCreatedBy() == null || project.getCreatedBy().isBlank()) {
                project.setCreatedBy(actor);
                changed = true;
            }
            if (project.getUpdatedBy() == null || project.getUpdatedBy().isBlank()) {
                project.setUpdatedBy(actor);
                changed = true;
            }
            if (changed) {
                projectRepository.save(project);
            }
        }
    }

    private void backfillMemberships() {
        for (Project project : projectRepository.findAll()) {
            String owner = project.getOwner();
            if (owner == null || owner.isBlank()
                    || projectMemberRepository.existsByProjectIdAndUsername(project.getId(), owner)) {
                continue;
            }
            ProjectMember member = new ProjectMember();
            member.setProjectId(project.getId());
            member.setUsername(owner);
            member.setRole(ProjectMember.ROLE_OWNER);
            projectMemberRepository.save(member);
        }
    }

    private void backfillAudit(String actor) {
        backfillAuditColumns(httpMockRuleRepository.findAll(), httpMockRuleRepository::saveAll, actor);
        backfillAuditColumns(methodMockRuleRepository.findAll(), methodMockRuleRepository::saveAll, actor);
        backfillAuditColumns(mqTopicRepository.findAll(), mqTopicRepository::saveAll, actor);
        backfillAuditColumns(mqRuleRepository.findAll(), mqRuleRepository::saveAll, actor);
        backfillAuditColumns(cacheEntryRepository.findAll(), cacheEntryRepository::saveAll, actor);
    }

    private <T extends Auditable> void backfillAuditColumns(List<T> items, Consumer<List<T>> saver,
                                                            String actor) {
        List<T> changed = new ArrayList<>();
        for (T item : items) {
            boolean dirty = false;
            if (item.getCreatedBy() == null || item.getCreatedBy().isBlank()) {
                item.setCreatedBy(actor);
                dirty = true;
            }
            if (item.getUpdatedBy() == null || item.getUpdatedBy().isBlank()) {
                item.setUpdatedBy(actor);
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

    private void seedDemoProject(String actor) {
        Project project = projectService.create(new ProjectRequest(
                "DEMO", "Demo project", "Seeded project used by the verification scripts"), actor);
        // Every project is created with a default environment; seeded rules live there so the
        // zero-header demo path keeps working.
        Environment env = projectService.ensureDefaultEnvironment(project.getId());
        projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development", "Seeded non-default environment", null));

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
                true,
                null,
                null));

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
                true,
                null,
                null));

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
                true,
                null,
                null));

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
                true,
                null,
                null));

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
                true,
                env.getId()));

        cacheService.set(project.getId(), new CacheSetRequest("demo:key", "hello-cache", 0), env.getCode());
    }
}
