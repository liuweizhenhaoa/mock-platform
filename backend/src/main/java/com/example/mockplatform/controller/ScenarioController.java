package com.example.mockplatform.controller;

import com.example.mockplatform.dto.ScenarioRequest;
import com.example.mockplatform.dto.ScenarioView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.security.AccessLevel;
import com.example.mockplatform.security.ProjectGuard;
import com.example.mockplatform.service.ScenarioService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 场景化 Case 组合（backlog #2 / R21）。读=VIEW，写=EDIT，沿用规则页同一套环境守卫；
 * 「启用场景」在生产环境被 ProductionGuard 拒绝（停用任何环境都允许）。
 */
@RestController
@RequestMapping("/api")
public class ScenarioController {

    private final ProjectGuard projectGuard;
    private final ScenarioService scenarioService;

    public ScenarioController(ProjectGuard projectGuard, ScenarioService scenarioService) {
        this.projectGuard = projectGuard;
        this.scenarioService = scenarioService;
    }

    @GetMapping("/projects/{projectId}/scenarios")
    public List<ScenarioView> list(@PathVariable Long projectId,
                                   @RequestParam String environment) {
        Environment env = projectGuard.requireEnvironmentByCodeForRead(projectId, environment);
        return scenarioService.list(projectId, env.getId());
    }

    @PostMapping("/projects/{projectId}/scenarios")
    @ResponseStatus(HttpStatus.CREATED)
    public ScenarioView create(@PathVariable Long projectId, @RequestBody ScenarioRequest request) {
        if (request == null || request.environmentId() == null) {
            throw new IllegalArgumentException("必须指定 environmentId");
        }
        Environment env = projectGuard.requireRequestedEnvironment(
                projectId, request.environmentId(), AccessLevel.EDIT);
        return scenarioService.create(projectId, env, request);
    }

    @PutMapping("/projects/{projectId}/scenarios/{id}")
    public ScenarioView update(@PathVariable Long projectId, @PathVariable Long id,
                               @RequestBody ScenarioRequest request) {
        Long environmentId = scenarioService.environmentIdOf(projectId, id);
        projectGuard.requireRequestedEnvironment(projectId, environmentId,
                AccessLevel.EDIT);
        return scenarioService.update(projectId, id, request);
    }

    @DeleteMapping("/projects/{projectId}/scenarios/{id}")
    public Map<String, Object> delete(@PathVariable Long projectId, @PathVariable Long id) {
        Long environmentId = scenarioService.environmentIdOf(projectId, id);
        projectGuard.requireRequestedEnvironment(projectId, environmentId,
                AccessLevel.EDIT);
        scenarioService.delete(projectId, id);
        return Map.of("deleted", true);
    }

    /** 切换环境的「当前生效场景」：{@code {"scenarioId": 3}} 启用、{@code {"scenarioId": null}} 停用。 */
    @PutMapping("/projects/{projectId}/scenarios/active")
    public Map<String, Object> setActive(@PathVariable Long projectId,
                                         @RequestParam String environment,
                                         @RequestBody Map<String, Object> body) {
        Environment env = projectGuard.requireEnvironmentByCodeForWrite(projectId, environment);
        Object raw = body == null ? null : body.get("scenarioId");
        Long scenarioId = null;
        if (raw instanceof Number number) {
            scenarioId = number.longValue();
        } else if (raw instanceof String text && !text.isBlank()) {
            try {
                scenarioId = Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("scenarioId 必须是数字或 null");
            }
        } else if (raw != null) {
            throw new IllegalArgumentException("scenarioId 必须是数字或 null");
        }
        Long activeId = scenarioService.setActive(projectId, env, scenarioId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("environmentId", env.getId());
        out.put("activeScenarioId", activeId);
        return out;
    }
}
