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
 * 未知名称保持字面。R23 在此之上加「响应字段抽取」：成员的 {@code extract} 配置在该规则命中时
 * 从渲染后的响应里抽标量进<b>动态变量</b>（{@link ScenarioExtractionService}，内存级、随场景
 * 启用/停用/删除清空），渲染时动态值覆盖同名静态值——即「前一步命中 → 抽取 → 后一步渲染」。</p>
 */
@Service
public class ScenarioService {

    public static final int MAX_ITEMS = 50;
    private static final int MAX_NAME_LENGTH = 128;
    private static final int MAX_DESCRIPTION_LENGTH = 512;
    private static final int MAX_VARIABLES_JSON_LENGTH = 64 * 1024;
    public static final int MAX_VARIABLES = 50;
    public static final int MAX_VARIABLE_VALUE_LENGTH = 2048;
    /** 单成员的抽取条数上限；全场景抽取总条数受 MAX_EXTRACTED_VARIABLES(50) 约束。 */
    public static final int MAX_EXTRACTS_PER_ITEM = 10;
    /** Case 名要能作为 HTTP 头值由 SDK 发出，口径与配置下发 caseLabel 一致。 */
    private static final Pattern CASE_NAME_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}");
    /** 变量名要能进 {{var.x}} 占位符且不与内置 token 前缀冲突：字母/下划线开头，允许 -。 */
    private static final Pattern VARIABLE_NAME_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");
    /** R26 步骤条件算子：所有算子都作用在「静态+抽取后」的当前变量表上。 */
    static final Set<String> CONDITION_OPS = Set.of("equals", "notEquals", "exists", "notExists");
    private static final int MAX_CONDITION_VALUE_LENGTH = 2048;

    private final MockScenarioRepository scenarioRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;
    private final ScenarioExtractionService extractionService;
    private final ScenarioFlowService flowService;

    public ScenarioService(MockScenarioRepository scenarioRepository,
                           EnvironmentRepository environmentRepository,
                           HttpMockRuleRepository ruleRepository,
                           JsonSupport jsonSupport,
                           ActivityService activityService,
                           ScenarioExtractionService extractionService,
                           ScenarioFlowService flowService) {
        this.scenarioRepository = scenarioRepository;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
        this.extractionService = extractionService;
        this.flowService = flowService;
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
        Map<Long, List<ExtractRule>> extracts = new LinkedHashMap<>();
        Map<Long, StepConfig> steps = new LinkedHashMap<>();
        int stepIndex = 0;
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Long ruleId = longOf(item.get("ruleId"));
            String caseName = textOf(item.get("caseName"));
            if (ruleId != null && caseName != null && CASE_NAME_PATTERN.matcher(caseName).matches()) {
                cases.putIfAbsent(ruleId, caseName);
                List<ExtractRule> rules = parseExtracts(item.get("extract"));
                if (!rules.isEmpty()) {
                    extracts.putIfAbsent(ruleId, rules);
                }
                if (!steps.containsKey(ruleId)) {
                    // 步骤顺序 = itemsJson 数组顺序（与编辑器成员顺序一致）。
                    steps.put(ruleId, new StepConfig(stepIndex++, parseCondition(item.get("when"))));
                }
            }
        }
        return new ActiveScenario(scenario.getId(), scenario.getName(),
                Map.copyOf(cases), parseVariables(scenario.getVariablesJson()), Map.copyOf(extracts),
                Map.copyOf(steps), parseOrchestration(scenario.getOrchestrationJson()));
    }

    /** 生效场景的运行时快照（不可变）。{@code injectedCase} 由命中链路按请求补记，不在这里算。 */
    public record ActiveScenario(Long id, String name,
                                 Map<Long, String> cases, Map<String, String> variables,
                                 Map<Long, List<ExtractRule>> extracts,
                                 Map<Long, StepConfig> steps,
                                 Orchestration orchestration) {
    }

    /** 单条响应字段抽取规则（R23）：命中该成员时用 {@code from} 路径抽标量写入变量 {@code variable}。 */
    public record ExtractRule(String variable, String from) {
    }

    /** 步骤编排模式（R26）：free 自由（默认，兼容旧场景）或 ordered 按成员顺序依次命中。 */
    public record Orchestration(String mode, boolean loop) {
        public static final Orchestration FREE = new Orchestration("free", false);

        public boolean ordered() {
            return "ordered".equals(mode);
        }
    }

    /** 成员条件（R26）：评估当前（静态 + 抽取后合并）变量表。 */
    public record StepCondition(String var, String op, String value) {
        public boolean test(Map<String, String> variables) {
            String actual = variables == null ? null : variables.get(var);
            return switch (op) {
                case "exists" -> actual != null;
                case "notExists" -> actual == null;
                case "equals" -> actual != null && actual.equals(value);
                case "notEquals" -> actual == null || !actual.equals(value);
                default -> false;
            };
        }
    }

    /** 成员的步骤配置：0 基下标 + 可选条件。 */
    public record StepConfig(int index, StepCondition when) {
        public boolean conditioned() {
            return when != null;
        }
    }

    /**
     * 一次请求针对场景成员的单步判定结果（R26）。
     *
     * <p>{@code outcome}：{@code injected} 注入 Case；{@code condition-false} 条件不满足不注入；
     * {@code waiting} 有序模式下还没轮到这一步；{@code passed} 这一步已经走过；{@code done} 整套
     * 步骤已走完且未开循环——后四种都不注入，请求回落默认应答。</p>
     */
    public record StepDecision(int index, int total, int expected, String outcome,
                               boolean ordered, boolean loop, boolean conditioned) {
        public boolean injected() {
            return "injected".equals(outcome);
        }

        /** 是否值得在响应头/日志里留下步骤证据（有序模式或有条件时；纯自由无条件保持旧行为）。 */
        public boolean reportable() {
            return ordered || conditioned;
        }

        /** 响应头 X-Mock-Scenario-Step 的值：{@code <步骤序号1基>/<总数>:<outcome>}。 */
        public String headerValue() {
            return (index + 1) + "/" + total + ":" + outcome;
        }

        /** 注入成功后期望步的游标；自由模式或未注入返回 null。 */
        public Integer nextCursor() {
            if (!ordered || !injected()) {
                return null;
            }
            int next = index + 1;
            if (next >= total) {
                return loop ? 0 : total;
            }
            return next;
        }
    }

    /**
     * 单步判定（R26）：自由模式只看条件；有序模式先看游标是否正指向这一步（且未走完），再看条件。
     * {@code cursor} 是场景当前期望步下标（来自 {@link ScenarioFlowService}）。
     */
    public StepDecision decideStep(ActiveScenario active, Long ruleId, Map<String, String> variables,
                                   int cursor) {
        if (active == null || ruleId == null) {
            return null;
        }
        StepConfig step = active.steps().get(ruleId);
        if (step == null) {
            return null;
        }
        int total = active.steps().size();
        Orchestration orchestration = active.orchestration() == null
                ? Orchestration.FREE : active.orchestration();
        boolean conditionOk = !step.conditioned() || step.when().test(variables);
        if (!orchestration.ordered()) {
            return new StepDecision(step.index(), total, step.index(),
                    conditionOk ? "injected" : "condition-false", false, false, step.conditioned());
        }
        int expected = Math.min(Math.max(cursor, 0), total);
        String outcome;
        if (cursor >= total) {
            outcome = "done";
        } else if (step.index() < cursor) {
            outcome = "passed";
        } else if (step.index() > cursor) {
            outcome = "waiting";
        } else if (!conditionOk) {
            outcome = "condition-false";
        } else {
            outcome = "injected";
        }
        return new StepDecision(step.index(), total, expected, outcome,
                true, orchestration.loop(), step.conditioned());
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
        int stepIndex = 0;
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("ruleId", item.get("ruleId"));
            view.put("method", item.get("method"));
            view.put("path", item.get("path"));
            view.put("case", item.get("caseName"));
            StepCondition when = parseCondition(item.get("when"));
            if (when != null) {
                Map<String, Object> whenView = new LinkedHashMap<>();
                whenView.put("var", when.var());
                whenView.put("op", when.op());
                if (when.value() != null) {
                    whenView.put("value", when.value());
                }
                view.put("when", whenView);
            }
            if (parseOrchestration(scenario.getOrchestrationJson()).ordered()) {
                view.put("step", ++stepIndex);
            }
            items.add(view);
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("id", scenario.getId());
        block.put("name", scenario.getName());
        block.put("items", items);
        Map<String, String> variables = new LinkedHashMap<>(parseVariables(scenario.getVariablesJson()));
        // R23：动态抽取值覆盖同名静态值——config 呈现的是「当前生效值」，重启/停用后回到静态视图。
        variables.putAll(extractionService.snapshot(scenario.getId()));
        if (!variables.isEmpty()) {
            // 变量随场景下发：前端 SDK / 脚本可以直接看到当前环境的场景上下文值。
            block.put("variables", variables);
        }
        Orchestration orchestration = parseOrchestration(scenario.getOrchestrationJson());
        if (orchestration.ordered()) {
            Map<String, Object> flow = new LinkedHashMap<>();
            flow.put("mode", "ordered");
            flow.put("loop", orchestration.loop());
            block.put("orchestration", flow);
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
        List<ScenarioRequest.Item> chosen = chooseItems(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, environment.getId(), chosen);
        String variablesJson = serializeVariables(request.variables());
        String orchestrationJson = serializeOrchestration(request.orchestration());

        MockScenario scenario = new MockScenario();
        scenario.setProjectId(projectId);
        scenario.setEnvironmentId(environment.getId());
        scenario.setName(name);
        scenario.setDescription(description);
        scenario.setItemsJson(jsonSupport.write(items));
        scenario.setVariablesJson(variablesJson);
        scenario.setOrchestrationJson(orchestrationJson);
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
        List<ScenarioRequest.Item> chosen = chooseItems(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, scenario.getEnvironmentId(), chosen);
        scenario.setName(name);
        scenario.setDescription(description);
        scenario.setItemsJson(jsonSupport.write(items));
        scenario.setVariablesJson(serializeVariables(request.variables()));
        scenario.setOrchestrationJson(serializeOrchestration(request.orchestration()));
        scenarioRepository.save(scenario);
        // 成员顺序/条件/编排可能变化：重置步骤游标与抽取状态，避免半旧半新。
        flowService.clear(scenarioId);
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
        extractionService.clear(scenario.getId());
        flowService.clear(scenario.getId());
        recordActivity(scenario, "SCENARIO_DELETED", "删除场景 " + scenario.getName());
    }

    /**
     * 设置/清除环境当前的生效场景。{@code scenarioId == null} 表示停用（清除），任何环境都允许；
     * 启用则要求场景属于该环境且环境非生产——启用会改变 /mock 的默认应答，生产禁止。
     */
    @Transactional
    public Long setActive(Long projectId, Environment environment, Long scenarioId) {
        if (scenarioId == null) {
            // 停用同样清空联动状态：下次启用从干净开始（R23 的确定性语义）。
            extractionService.clear(environment.getActiveScenarioId());
            flowService.clear(environment.getActiveScenarioId());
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
        extractionService.clear(scenario.getId());
        flowService.clear(scenario.getId());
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

    /**
     * 成员入参的预校验（R23 起带抽取）：ruleId 必填且去重（保留首次出现的抽取配置），
     * 条数上限沿用 MAX_ITEMS。返回的列表按输入顺序进入 snapshotItems。
     */
    private List<ScenarioRequest.Item> chooseItems(List<ScenarioRequest.Item> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("场景至少需要一个接口成员");
        }
        if (items.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("场景成员不能超过 " + MAX_ITEMS + " 个");
        }
        Set<Long> seen = new LinkedHashSet<>();
        List<ScenarioRequest.Item> chosen = new ArrayList<>();
        int totalExtracts = 0;
        for (ScenarioRequest.Item item : items) {
            Long ruleId = item == null ? null : item.ruleId();
            if (ruleId == null) {
                throw new IllegalArgumentException("场景成员必须携带 ruleId");
            }
            int size = item.extract() == null ? 0 : item.extract().size();
            totalExtracts += size;
            if (totalExtracts > ScenarioExtractionService.MAX_EXTRACTED_VARIABLES) {
                throw new IllegalArgumentException("全场景的响应字段抽取不能超过 "
                        + ScenarioExtractionService.MAX_EXTRACTED_VARIABLES + " 个变量");
            }
            if (seen.add(ruleId)) {
                chosen.add(item);
            }
        }
        return chosen;
    }

    /**
     * 校验成员并落快照：每条必须是本环境的规则、且是「可切换 Case」（MockCaseMarker 判名）。
     * 快照记下当时的 method/path/caseName/规则名与抽取配置，供列表展示、运行时注入与 R23 抽取。
     */
    private List<Map<String, Object>> snapshotItems(Long projectId, Long environmentId,
                                                    List<ScenarioRequest.Item> chosen) {
        Map<Long, HttpMockRule> byId = new LinkedHashMap<>();
        for (HttpMockRule rule : ruleRepository
                .findByProjectIdAndEnvironmentIdOrderByPriorityDescIdAsc(projectId, environmentId)) {
            byId.put(rule.getId(), rule);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, String> byEndpoint = new LinkedHashMap<>();
        for (ScenarioRequest.Item chosenItem : chosen) {
            Long ruleId = chosenItem.ruleId();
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
            String existing = byEndpoint.putIfAbsent(endpoint, caseName);
            if (existing != null) {
                // 「每个接口各选一个 Case」是场景的基本语义；同接口放两个 Case 只会让注入歧义。
                throw new IllegalArgumentException("接口 " + endpoint + " 已选择 Case「" + existing
                        + "」，同一接口在场景里只能选一个 Case");
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("ruleId", rule.getId());
            item.put("method", method);
            item.put("path", rule.getPath());
            item.put("caseName", caseName);
            item.put("ruleName", rule.getName());
            List<Map<String, String>> extracts = validateExtracts(chosenItem.extract());
            if (!extracts.isEmpty()) {
                item.put("extract", extracts);
            }
            Map<String, Object> when = validateCondition(chosenItem.when());
            if (when != null) {
                item.put("when", when);
            }
            items.add(item);
        }
        return items;
    }

    /**
     * 成员抽取配置的保存时校验（R23）：条数、变量名口径（同静态变量）、路径口径
     * （JsonPathLite.PATH_PATTERN）、同成员变量名去重。非法即 400，绝不带病落盘。
     */
    private List<Map<String, String>> validateExtracts(List<ScenarioRequest.Extract> extract) {
        if (extract == null || extract.isEmpty()) {
            return List.of();
        }
        if (extract.size() > MAX_EXTRACTS_PER_ITEM) {
            throw new IllegalArgumentException("单个成员的响应字段抽取不能超过 " + MAX_EXTRACTS_PER_ITEM + " 条");
        }
        List<Map<String, String>> out = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (ScenarioRequest.Extract entry : extract) {
            String var = entry == null ? null : entry.var();
            String from = entry == null ? null : entry.from();
            var = var == null ? "" : var.trim();
            from = from == null ? "" : from.trim();
            if (var.isEmpty() && from.isEmpty()) {
                continue; // 空行容忍：前端未填完的行不阻塞保存
            }
            if (var.isEmpty() || !VARIABLE_NAME_PATTERN.matcher(var).matches()) {
                throw new IllegalArgumentException("抽取变量名「" + var + "」不合法："
                        + "需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64");
            }
            if (from.isEmpty() || from.length() > JsonPathLite.MAX_PATH_LENGTH
                    || !JsonPathLite.PATH_PATTERN.matcher(from).matches()) {
                throw new IllegalArgumentException("变量「" + var + "」的抽取路径「" + from
                        + "」不合法：需为点号字段与数字下标组合，如 data.order.id 或 items[0].sku");
            }
            if (!names.add(var)) {
                throw new IllegalArgumentException("同一成员里抽取变量「" + var + "」重复定义");
            }
            Map<String, String> row = new LinkedHashMap<>();
            row.put("var", var);
            row.put("from", from);
            out.add(row);
        }
        return out;
    }

    /** 运行时读抽取配置：保存后存储被外部改坏时坏条目跳过，绝不让 /mock 报错。 */
    private List<ExtractRule> parseExtracts(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<ExtractRule> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Object row : list) {
            if (!(row instanceof Map<?, ?> map)) {
                continue;
            }
            String var = textOf(map.get("var"));
            String from = textOf(map.get("from"));
            if (var == null || from == null) {
                continue;
            }
            var = var.trim();
            from = from.trim();
            if (!VARIABLE_NAME_PATTERN.matcher(var).matches()
                    || from.length() > JsonPathLite.MAX_PATH_LENGTH
                    || !JsonPathLite.PATH_PATTERN.matcher(from).matches()) {
                continue;
            }
            if (seen.add(var)) {
                out.add(new ExtractRule(var, from));
            }
            if (out.size() >= MAX_EXTRACTS_PER_ITEM) {
                break;
            }
        }
        return List.copyOf(out);
    }

    /** 编排配置保存时校验与规范化（R26）；null / free 且不循环 → 存 null（兼容旧行）。 */
    private String serializeOrchestration(ScenarioRequest.Orchestration orchestration) {
        if (orchestration == null) {
            return null;
        }
        String rawMode = orchestration.mode() == null ? "" : orchestration.mode().trim().toLowerCase(Locale.ROOT);
        String mode = rawMode.isEmpty() ? "free" : rawMode;
        if (!"free".equals(mode) && !"ordered".equals(mode)) {
            throw new IllegalArgumentException("步骤编排模式只支持 free（自由）或 ordered（按步骤顺序）");
        }
        boolean loop = Boolean.TRUE.equals(orchestration.loop());
        if ("free".equals(mode)) {
            if (loop) {
                throw new IllegalArgumentException("循环（loop）只在步骤编排模式 ordered 下可用");
            }
            return null;
        }
        Map<String, Object> stored = new LinkedHashMap<>();
        stored.put("mode", "ordered");
        stored.put("loop", loop);
        return jsonSupport.write(stored);
    }

    /** 运行时读编排：存储被外部改坏时退回 free，不让 /mock 报错。 */
    private Orchestration parseOrchestration(String orchestrationJson) {
        if (orchestrationJson == null || orchestrationJson.isBlank()) {
            return Orchestration.FREE;
        }
        try {
            Map<String, Object> parsed = jsonSupport.read(orchestrationJson,
                    new TypeReference<Map<String, Object>>() {
                    });
            if (parsed == null) {
                return Orchestration.FREE;
            }
            String mode = textOf(parsed.get("mode"));
            boolean loop = Boolean.TRUE.equals(parsed.get("loop"));
            if ("ordered".equals(mode)) {
                return new Orchestration("ordered", loop);
            }
            return Orchestration.FREE;
        } catch (RuntimeException e) {
            return Orchestration.FREE;
        }
    }

    /** 成员条件保存时校验（R26）：变量名同变量口径、算子白名单、值约束。全空返回 null。 */
    private Map<String, Object> validateCondition(ScenarioRequest.When when) {
        if (when == null) {
            return null;
        }
        String var = when.var() == null ? "" : when.var().trim();
        String op = when.op() == null ? "" : when.op().trim();
        String value = when.value();
        if (var.isEmpty() && op.isEmpty() && (value == null || value.isEmpty())) {
            return null; // 前端未填完的空行不阻塞保存
        }
        if (!VARIABLE_NAME_PATTERN.matcher(var).matches()) {
            throw new IllegalArgumentException("条件变量名「" + var + "」不合法："
                    + "需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64");
        }
        if (!CONDITION_OPS.contains(op)) {
            throw new IllegalArgumentException("条件算子「" + op + "」不支持：只支持 "
                    + "equals / notEquals / exists / notExists");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("var", var);
        out.put("op", op);
        if ("exists".equals(op) || "notExists".equals(op)) {
            if (value != null && !value.isEmpty()) {
                throw new IllegalArgumentException("条件算子 " + op + " 不接受比较值 value（判断变量是否存在）");
            }
        } else {
            if (value == null) {
                throw new IllegalArgumentException("条件算子 " + op + " 需要提供比较值 value");
            }
            if (value.length() > MAX_CONDITION_VALUE_LENGTH) {
                throw new IllegalArgumentException("条件比较值不能超过 " + MAX_CONDITION_VALUE_LENGTH + " 字符");
            }
            out.put("value", value);
        }
        return out;
    }

    /** 运行时读条件：存储被改坏时忽略条件（视为无条件），不让 /mock 报错。 */
    private StepCondition parseCondition(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return null;
        }
        String var = textOf(map.get("var"));
        String op = textOf(map.get("op"));
        String value = map.get("value") == null ? null : String.valueOf(map.get("value"));
        if (var == null || op == null) {
            return null;
        }
        var = var.trim();
        op = op.trim();
        if (!VARIABLE_NAME_PATTERN.matcher(var).matches() || !CONDITION_OPS.contains(op)) {
            return null;
        }
        boolean presenceOnly = "exists".equals(op) || "notExists".equals(op);
        if (presenceOnly) {
            value = null;
        } else if (value == null || value.length() > MAX_CONDITION_VALUE_LENGTH) {
            return null;
        }
        return new StepCondition(var, op, value);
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
                // 「前一步响应抽取到变量」已由 R23 的成员 extract 配置承载；静态值本身仍只接受字符串。
                throw new IllegalArgumentException("变量「" + name + "」的值只支持字符串"
                        + "（跨接口联动请用成员的「响应字段抽取」配置）");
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
            List<ScenarioView.Extract> extracts = new ArrayList<>();
            for (ExtractRule rule2 : parseExtracts(item.get("extract"))) {
                extracts.add(new ScenarioView.Extract(rule2.variable(), rule2.from()));
            }
            StepCondition condition = parseCondition(item.get("when"));
            ScenarioView.When whenView = condition == null ? null
                    : new ScenarioView.When(condition.var(), condition.op(), condition.value());
            items.add(new ScenarioView.Item(
                    ruleId,
                    textOf(item.get("method")),
                    textOf(item.get("path")),
                    textOf(item.get("caseName")),
                    textOf(item.get("ruleName")),
                    rule == null ? null : rule.isEnabled(),
                    rule == null ? null
                            : rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now),
                    extracts,
                    whenView));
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
        Orchestration orchestration = parseOrchestration(scenario.getOrchestrationJson());
        return new ScenarioView(scenario.getId(), scenario.getProjectId(), scenario.getEnvironmentId(),
                scenario.getName(), scenario.getDescription(), active, items, variables,
                new ScenarioView.Orchestration(orchestration.mode(), orchestration.loop()),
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
