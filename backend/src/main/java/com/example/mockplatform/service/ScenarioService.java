package com.example.mockplatform.service;

import com.example.mockplatform.common.NotFoundException;
import com.example.mockplatform.dto.ScenarioRequest;
import com.example.mockplatform.dto.ScenarioView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.MockScenario;
import com.example.mockplatform.repository.EnvironmentRepository;
import com.example.mockplatform.repository.HttpMockRuleRepository;
import com.example.mockplatform.repository.MockScenarioRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 场景化 Case 组合（backlog #2 / R21）：场景 = 同一环境下「每个接口选一个 Case」的命名打包；
 * 环境表上的 {@code activeScenarioId} 是「当前生效场景」（每环境一份、平台级共享，所有人可见）。
 *
 * <p>生效语义刻意做得极小：命中链路只在请求没有显式带 {@code X-Mock-Case} 头时，按生效场景给
 * 请求注入对应 Case 名，其余全部交给既有规则匹配（优先级、回落、认领判定都由 {@link MockCaseMarker}
 * 单点说了算）。场景从不复制/改写规则，删除场景或停用场景只是让注入消失。</p>
 *
 * <p>{@code variablesJson} 自 R22 起是「场景静态变量」：启用场景后，命中响应的 Body 与自定义
 * 响应头里的 {@code {{var.名称}}}（裸名 {@code {{名称}}} 亦可，内置 token 优先）按变量值渲染；
 * 未知名称保持字面。结构化的「从上一个接口响应抽取」值形态预留给后续轮次，当前只接受字符串值。</p>
 */
@Service
public class ScenarioService {

    public static final int MAX_ITEMS = 50;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_DESCRIPTION_LENGTH = 512;
    private static final int MAX_VARIABLES_JSON_LENGTH = 64 * 1024;
    public static final int MAX_VARIABLES = 50;
    public static final int MAX_VARIABLE_VALUE_LENGTH = 2048;
    /** Case 名要能作为 HTTP 头值由 SDK 发出，口径与配置下发 caseLabel 一致。 */
    private static final Pattern CASE_NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");
    /** 变量名要能进 {{var.x}} 占位符且不与内置 token 前缀冲突：字母/下划线开头，允许 -。 */
    private static final Pattern VARIABLE_NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

    private final MockScenarioRepository scenarioRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;

    public ScenarioService(MockScenarioRepository scenarioRepository,
                           EnvironmentRepository environmentRepository,
                           HttpMockRuleRepository ruleRepository,
                           JsonSupport jsonSupport,
                           ActivityService activityService) {
        this.scenarioRepository = scenarioRepository;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
    }

    // ------------------------------------------------------------------ reads

    @Transactional(readOnly = true)
    public List<ScenarioView> list(Long projectId, Long environmentId) {
        Long activeId = activeScenarioId(environmentId);
        List<ScenarioView> out = new ArrayList<>();
        for (MockScenario scenario : scenarioRepository
                .findByProjectIdAndEnvironmentIdOrderByIdAsc(projectId, environmentId)) {
            out.add(view(scenario, scenario.getId().equals(activeId)));
        }
        return out;
    }

    /** 环境行上的当前生效场景 id（环境不存在时为 null，调用方已有守卫时不会触发）。 */
    public Long activeScenarioId(Long environmentId) {
        if (environmentId == null) {
            return null;
        }
        return environmentRepository.findById(environmentId)
                .map(Environment::getActiveScenarioId)
                .orElse(null);
    }

    /**
     * 运行时注入查询：返回「生效场景里 ruleId → Case 名」。空 Map 表示不注入（无生效场景、
     * 场景已被删/换环境、或成员全非法）。故意不做缓存：这是一个按主键的点查，激活场景是低频
     * 管理动作，宁可每次读真值也不给重启/多实例留陈旧窗口。
     */
    @Transactional(readOnly = true)
    public Map<Long, String> activeCaseMap(Environment environment) {
        ActiveScenario active = activeScenario(environment);
        return active == null ? Map.of() : active.cases();
    }

    /**
     * 一次点查取回生效场景的运行时快照（注入 Case 表 + 变量表 + 名字）；无生效场景返回 null。
     * 热路径由调用方先判 {@code environment.getActiveScenarioId()} 是否为空来避免多余查询。
     */
    @Transactional(readOnly = true)
    public ActiveScenario activeScenario(Environment environment) {
        Long activeId = environment == null ? null : environment.getActiveScenarioId();
        if (activeId == null) {
            return null;
        }
        MockScenario scenario = scenarioRepository.findById(activeId).orElse(null);
        if (scenario == null || !scenario.getEnvironmentId().equals(environment.getId())) {
            return null;
        }
        Map<Long, String> cases = new LinkedHashMap<>();
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Long ruleId = longOf(item.get("ruleId"));
            String caseName = textOf(item.get("caseName"));
            if (ruleId != null && caseName != null && CASE_NAME_PATTERN.matcher(caseName).matches()) {
                cases.putIfAbsent(ruleId, caseName);
            }
        }
        return new ActiveScenario(scenario.getId(), scenario.getName(),
                Map.copyOf(cases), parseVariables(scenario.getVariablesJson()));
    }

    /** 生效场景的运行时快照（不可变）。{@code injectedCase} 由命中链路按请求补记，不在这里算。 */
    public record ActiveScenario(Long id, String name,
                                 Map<Long, String> cases, Map<String, String> variables) {
    }

    /** 配置下发的只读增量块（生产环境由调用方屏蔽）；无生效场景返回 null（non_null 序列化会省略）。 */
    @Transactional(readOnly = true)
    public Map<String, Object> configBlock(Environment environment) {
        Long activeId = environment == null ? null : environment.getActiveScenarioId();
        if (activeId == null) {
            return null;
        }
        MockScenario scenario = scenarioRepository.findById(activeId).orElse(null);
        if (scenario == null || !scenario.getEnvironmentId().equals(environment.getId())) {
            return null;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("ruleId", item.get("ruleId"));
            view.put("method", item.get("method"));
            view.put("path", item.get("path"));
            view.put("case", item.get("caseName"));
            items.add(view);
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("id", scenario.getId());
        block.put("name", scenario.getName());
        block.put("items", items);
        Map<String, String> variables = parseVariables(scenario.getVariablesJson());
        if (!variables.isEmpty()) {
            // 变量随场景下发：前端 SDK / 脚本可以直接看到当前环境的场景上下文值。
            block.put("variables", variables);
        }
        return block;
    }

    /** 供控制器做环境级权限守卫前先取场景所属环境；未知 id 直接 404。 */
    @Transactional(readOnly = true)
    public Long environmentIdOf(Long projectId, Long scenarioId) {
        return requireScenario(projectId, scenarioId).getEnvironmentId();
    }

    // ------------------------------------------------------------------ writes

    @Transactional
    public ScenarioView create(Long projectId, Environment environment, ScenarioRequest request) {
        String name = requireName(request.name(), projectId, environment.getId(), null);
        String description = requireDescription(request.description());
        List<Long> ruleIds = requireItemRuleIds(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, environment.getId(), ruleIds);
        String variablesJson = serializeVariables(request.variables());

        MockScenario scenario = new MockScenario();
        scenario.setProjectId(projectId);
        scenario.setEnvironmentId(environment.getId());
        scenario.setName(name);
        scenario.setDescription(description);
        scenario.setItemsJson(jsonSupport.write(items));
        scenario.setVariablesJson(variablesJson);
        scenarioRepository.save(scenario);
        recordActivity(scenario, "SCENARIO_CREATED", "创建场景 " + name + "（" + items.size() + " 个成员）");
        return view(scenario, environment.getActiveScenarioId() != null
                && environment.getActiveScenarioId().equals(scenario.getId()));
    }

    @Transactional
    public ScenarioView update(Long projectId, Long scenarioId, ScenarioRequest request) {
        MockScenario scenario = requireScenario(projectId, scenarioId);
        String name = requireName(request.name(), projectId, scenario.getEnvironmentId(), scenarioId);
        String description = requireDescription(request.description());
        List<Long> ruleIds = requireItemRuleIds(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, scenario.getEnvironmentId(), ruleIds);
        scenario.setName(name);
        scenario.setDescription(description);
        scenario.setItemsJson(jsonSupport.write(items));
        scenario.setVariablesJson(serializeVariables(request.variables()));
        scenarioRepository.save(scenario);
        recordActivity(scenario, "SCENARIO_UPDATED", "更新场景 " + name + "（" + items.size() + " 个成员）");
        return view(scenario, isActive(scenario));
    }

    @Transactional
    public void delete(Long projectId, Long scenarioId) {
        MockScenario scenario = requireScenario(projectId, scenarioId);
        // 生效场景被删时清掉环境引用，环境回到「无场景」而不是留一个悬空 id。
        environmentRepository.findById(scenario.getEnvironmentId())
                .filter(env -> scenario.getId().equals(env.getActiveScenarioId()))
                .ifPresent(env -> {
                    env.setActiveScenarioId(null);
                    environmentRepository.save(env);
                });
        scenarioRepository.delete(scenario);
        recordActivity(scenario, "SCENARIO_DELETED", "删除场景 " + scenario.getName());
    }

    /**
     * 设置/清除环境当前的生效场景。{@code scenarioId == null} 表示停用（清除），任何环境都允许；
     * 启用则要求场景属于该环境且环境非生产——启用会改变 /mock 的默认应答，生产禁止。
     */
    @Transactional
    public Long setActive(Long projectId, Environment environment, Long scenarioId) {
        if (scenarioId == null) {
            environment.setActiveScenarioId(null);
            environmentRepository.save(environment);
            activityService.record(projectId, environment.getId(), "SCENARIO_DEACTIVATED",
                    "SCENARIO", null, null, "停用环境 " + environment.getCode() + " 的场景切换", null);
            return null;
        }
        MockScenario scenario = requireScenario(projectId, scenarioId);
        if (!scenario.getEnvironmentId().equals(environment.getId())) {
            throw new IllegalArgumentException("场景「" + scenario.getName() + "」不属于环境 "
                    + environment.getCode() + "，不能在该环境启用");
        }
        ProductionGuard.requireMockAllowed(environment, "启用场景");
        environment.setActiveScenarioId(scenario.getId());
        environmentRepository.save(environment);
        activityService.record(projectId, environment.getId(), "SCENARIO_ACTIVATED",
                "SCENARIO", scenario.getId(), scenario.getName(),
                "启用场景「" + scenario.getName() + "」", null);
        return scenario.getId();
    }

    // ------------------------------------------------------------------ internals

    private MockScenario requireScenario(Long projectId, Long scenarioId) {
        return scenarioRepository.findByIdAndProjectId(scenarioId, projectId)
                .orElseThrow(() -> new NotFoundException("Scenario " + scenarioId + " not found"));
    }

    private String requireName(String raw, Long projectId, Long environmentId, Long selfId) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("场景名不能为空");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("场景名不能超过 " + MAX_NAME_LENGTH + " 字符");
        }
        boolean duplicated = scenarioRepository
                .findByProjectIdAndEnvironmentIdOrderByIdAsc(projectId, environmentId).stream()
                .filter(s -> selfId == null || !s.getId().equals(selfId))
                .anyMatch(s -> s.getName().equalsIgnoreCase(name));
        if (duplicated) {
            throw new IllegalArgumentException("该环境下已存在同名场景「" + name + "」");
        }
        return name;
    }

    private String requireDescription(String raw) {
        String description = raw == null ? null : raw.trim();
        if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new IllegalArgumentException("场景说明不能超过 " + MAX_DESCRIPTION_LENGTH + " 字符");
        }
        return description;
    }

    private List<Long> requireItemRuleIds(List<ScenarioRequest.Item> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("场景至少需要一个接口成员");
        }
        if (items.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("场景成员不能超过 " + MAX_ITEMS + " 个");
        }
        Set<Long> ruleIds = new LinkedHashSet<>();
        for (ScenarioRequest.Item item : items) {
            Long ruleId = item == null ? null : item.ruleId();
            if (ruleId == null) {
                throw new IllegalArgumentException("场景成员必须携带 ruleId");
            }
            ruleIds.add(ruleId);
        }
        return List.copyOf(ruleIds);
    }

    /**
     * 校验成员并落快照：每条必须是本环境的规则、且是「可切换 Case」（MockCaseMarker 判名）。
     * 快照记下当时的 method/path/caseName/规则名，供列表展示与运行时注入。
     */
    private List<Map<String, Object>> snapshotItems(Long projectId, Long environmentId, List<Long> ruleIds) {
        Map<Long, HttpMockRule> byId = new LinkedHashMap<>();
        for (HttpMockRule rule : ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId)) {
            byId.put(rule.getId(), rule);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, String> byEndpoint = new LinkedHashMap<>();
        for (Long ruleId : ruleIds) {
            HttpMockRule rule = byId.get(ruleId);
            if (rule == null) {
                throw new IllegalArgumentException("规则 " + ruleId + " 不存在或不属于该环境");
            }
            String caseName = MockCaseMarker.caseNameOf(rule, jsonSupport);
            if (caseName == null) {
                throw new IllegalArgumentException("规则「" + rule.getName() + "」不是可切换的 Case"
                        + "（没有以 X-Mock-Case 条件命名），不能加入场景");
            }
            if (!CASE_NAME_PATTERN.matcher(caseName).matches()) {
                throw new IllegalArgumentException("Case 名「" + caseName + "」不是合法的 HTTP 头值，"
                        + "无法由 SDK 发送，不能加入场景");
            }
            String method = rule.getMethod() == null || rule.getMethod().isBlank()
                    ? "GET" : rule.getMethod().trim().toUpperCase(Locale.ROOT);
            String endpoint = method + " " + rule.getPath();
            String chosen = byEndpoint.putIfAbsent(endpoint, caseName);
            if (chosen != null) {
                // 「每个接口各选一个 Case」是场景的基本语义；同接口放两个 Case 只会让注入歧义。
                throw new IllegalArgumentException("接口 " + endpoint + " 已选择 Case「" + chosen
                        + "」，同一接口在场景里只能选一个 Case");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", rule.getId());
            item.put("method", method);
            item.put("path", rule.getPath());
            item.put("caseName", caseName);
            item.put("ruleName", rule.getName());
            items.add(item);
        }
        return items;
    }

    private String serializeVariables(Map<String, Object> variables) {
        if (variables == null || variables.isEmpty()) {
            return null;
        }
        if (variables.size() > MAX_VARIABLES) {
            throw new IllegalArgumentException("场景变量不能超过 " + MAX_VARIABLES + " 个");
        }
        for (Map.Entry<String, Object> entry : variables.entrySet()) {
            String name = entry.getKey();
            if (name == null || !VARIABLE_NAME_PATTERN.matcher(name.trim()).matches()) {
                throw new IllegalArgumentException("变量名「" + name + "」不合法："
                        + "需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64");
            }
            Object value = entry.getValue();
            if (!(value instanceof String text)) {
                // 「从上一个接口响应抽取」的结构化值形态预留给后续轮次，提前拒绝避免歧义语义。
                throw new IllegalArgumentException("变量「" + name + "」的值目前只支持字符串"
                        + "（响应字段抽取为后续能力）");
            }
            if (text.length() > MAX_VARIABLE_VALUE_LENGTH) {
                throw new IllegalArgumentException("变量「" + name + "」的值不能超过 "
                        + MAX_VARIABLE_VALUE_LENGTH + " 字符");
            }
        }
        String json = jsonSupport.write(variables);
        if (json.length() > MAX_VARIABLES_JSON_LENGTH) {
            throw new IllegalArgumentException("变量定义不能超过 " + MAX_VARIABLES_JSON_LENGTH + " 字节");
        }
        return json;
    }

    /** 运行时读变量：只取字符串值，存储被外部改坏时坏条目跳过而不是让 /mock 出错。 */
    private Map<String, String> parseVariables(String variablesJson) {
        if (variablesJson == null || variablesJson.isBlank()) {
            return Map.of();
        }
        Map<String, Object> parsed;
        try {
            parsed = jsonSupport.read(variablesJson, new TypeReference<Map<String, Object>>() {
            });
        } catch (RuntimeException e) {
            return Map.of();
        }
        if (parsed == null || parsed.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : parsed.entrySet()) {
            String name = entry.getKey();
            if (name == null || name.isBlank() || !(entry.getValue() instanceof String text)) {
                continue;
            }
            if (VARIABLE_NAME_PATTERN.matcher(name.trim()).matches()) {
                out.putIfAbsent(name.trim(), text);
            }
        }
        return Map.copyOf(out);
    }

    private List<Map<String, Object>> parseItems(String itemsJson) {
        try {
            List<Map<String, Object>> parsed = jsonSupport.read(itemsJson,
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            return parsed == null ? List.of() : parsed;
        } catch (RuntimeException e) {
            // 存储被外部改坏时宁可当作「无场景」也不能让 /mock 报错。
            return List.of();
        }
    }

    private boolean isActive(MockScenario scenario) {
        Long activeId = activeScenarioId(scenario.getEnvironmentId());
        return scenario.getId().equals(activeId);
    }

    private ScenarioView view(MockScenario scenario, boolean active) {
        Instant now = Instant.now();
        List<ScenarioView.Item> items = new ArrayList<>();
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Long ruleId = longOf(item.get("ruleId"));
            HttpMockRule rule = ruleId == null ? null
                    : ruleRepository.findById(ruleId).orElse(null);
            items.add(new ScenarioView.Item(
                    ruleId,
                    textOf(item.get("method")),
                    textOf(item.get("path")),
                    textOf(item.get("caseName")),
                    textOf(item.get("ruleName")),
                    rule == null ? null : rule.isEnabled(),
                    rule == null ? null
                            : rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now)));
        }
        Map<String, Object> variables = null;
        if (scenario.getVariablesJson() != null && !scenario.getVariablesJson().isBlank()) {
            try {
                variables = jsonSupport.read(scenario.getVariablesJson(),
                        new TypeReference<Map<String, Object>>() {
                        });
            } catch (RuntimeException e) {
                variables = null;
            }
        }
        return new ScenarioView(scenario.getId(), scenario.getProjectId(), scenario.getEnvironmentId(),
                scenario.getName(), scenario.getDescription(), active, items, variables,
                scenario.getCreatedBy(), scenario.getCreatedAt(), scenario.getUpdatedAt());
    }

    private void recordActivity(MockScenario scenario, String action, String summary) {
        activityService.record(scenario.getProjectId(), scenario.getEnvironmentId(), action,
                "SCENARIO", scenario.getId(), scenario.getName(), summary, null);
    }

    private static Long longOf(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static String textOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
