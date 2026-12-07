package com.example.mockplatform.config;

import com.example.mockplatform.dto.*;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.MqTopic;
import com.example.mockplatform.entity.Project;
import com.example.mockplatform.repository.ProjectRepository;
import com.example.mockplatform.service.*;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.Map;

@Component
public class DataSeeder implements ApplicationRunner {

    private final ProjectRepository projectRepository;
    private final ProjectService projectService;
    private final HttpRuleService httpRuleService;
    private final MethodRuleService methodRuleService;
    private final MqService mqService;
    private final CacheService cacheService;

    public DataSeeder(ProjectRepository projectRepository,
                      ProjectService projectService,
                      HttpRuleService httpRuleService,
                      MethodRuleService methodRuleService,
                      MqService mqService,
                      CacheService cacheService) {
        this.projectRepository = projectRepository;
        this.projectService = projectService;
        this.httpRuleService = httpRuleService;
        this.methodRuleService = methodRuleService;
        this.mqService = mqService;
        this.cacheService = cacheService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!projectRepository.existsByCode("DEMO")) {
            seedDemoProject();
        }
        backfillOwnership();
    }

    private void backfillOwnership() {
        for (Project project : projectRepository.findAll()) {
            boolean changed = false;
            if (project.getOwner() == null || project.getOwner().isBlank()) {
                project.setOwner("admin");
                changed = true;
            }
            if (project.getAgentToken() == null || project.getAgentToken().isBlank()) {
                project.setAgentToken(ProjectService.newAgentToken());
                changed = true;
            }
            if (changed) {
                projectRepository.save(project);
            }
        }
    }

    private void seedDemoProject() {
        Project project = projectService.create(new ProjectRequest(
                "DEMO", "Demo project", "Seeded project used by the verification scripts"), "admin");
        Environment env = projectService.createEnvironment(project.getId(),
                new EnvironmentRequest("dev", "Development"));

        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "Demo user by id",
                "/api/users/1",
                "GET",
                null,
                null,
                200,
                "application/json",
                "{\"id\":1,\"name\":\"Mocked Alice\",\"source\":\"http-mock\"}",
                20,
                10,
                true,
                env.getId()));

        httpRuleService.create(project.getId(), new HttpRuleRequest(
                "Demo search with query match",
                "/api/search",
                "GET",
                null,
                Map.of("keyword", "mock"),
                200,
                "application/json",
                "{\"total\":1,\"items\":[{\"id\":1,\"name\":\"Mocked result\"}]}",
                0,
                5,
                true,
                env.getId()));

        methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.example.demo.UserService",
                "getUser",
                "CONTAINS",
                "1",
                "{\"id\":\"1\",\"name\":\"Mocked Alice\",\"age\":18}",
                10,
                true));

        methodRuleService.create(project.getId(), new MethodRuleRequest(
                "com.example.demo.DemoUtils",
                "greeting",
                "EQUALS",
                "agent",
                "\"Hello from mock platform\"",
                9,
                true));

        MqTopic topic = mqService.createTopic(project.getId(), new MqTopicRequest(
                "demo-topic", "Seeded demo topic with auto reply"));
        mqService.createRule(topic.getId(), new MqRuleRequest(
                "Auto ack",
                "ANY",
                null,
                "{\"ack\":true,\"source\":\"mock-mq\"}",
                0,
                true));

        cacheService.set(project.getId(), new CacheSetRequest("demo:key", "hello-cache", 0));
    }
}
