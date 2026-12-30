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

    private final MockScenarioRepository scenarioRepository;
    private final EnvironmentRepository environmentRepository;
    private final HttpMockRuleRepository ruleRepository;
    private final JsonSupport jsonSupport;
    private final ActivityService activityService;
    private final ScenarioExtractionService extractionService;

    public ScenarioService(MockScenarioRepository scenarioRepository,
                           EnvironmentRepository environmentRepository,
                           HttpMockRuleRepository ruleRepository,
                           JsonSupport jsonSupport,
                           ActivityService activityService,
                           ScenarioExtractionService extractionService) {
        this.scenarioRepository = scenarioRepository;
        this.environmentRepository = environmentRepository;
        this.ruleRepository = ruleRepository;
        this.jsonSupport = jsonSupport;
        this.activityService = activityService;
        this.extractionService = extractionService;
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
        for (Map<String, Object> item : parseItems(scenario.getItemsJson())) {
            Long ruleId = longOf(item.get("ruleId"));
            String caseName = textOf(item.get("caseName"));
            if (ruleId != null && caseName != null && CASE_NAME_PATTERN.matcher(caseName).matches()) {
                cases.putIfAbsent(ruleId, caseName);
                List<ExtractRule> rules = parseExtracts(item.get("extract"));
                if (!rules.isEmpty()) {
                    extracts.putIfAbsent(ruleId, rules);
                }
            }
        }
        return new ActiveScenario(scenario.getId(), scenario.getName(),
                Map.copyOf(cases), parseVariables(scenario.getVariablesJson()), Map.copyOf(extracts));
    }

    /** 生效场景的运行时快照（不可变）。{@code injectedCase} 由命中链路按请求补记，不在这里算。 */
    public record ActiveScenario(Long id, String name,
                                 Map<Long, String> cases, Map<String, String> variables,
                                 Map<Long, List<ExtractRule>> extracts) {
    }

    /** 单条响应字段抽取规则（R23）：命中该成员时用 {@code from} 路径抽标量写入变量 {@code variable}。 */
    public record ExtractRule(String variable, String from) {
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
        Map<String, String> variables = new LinkedHashMap<>(parseVariables(scenario.getVariablesJson()));
        // R23：动态抽取值覆盖同名静态值——config 呈现的是「当前生效值」，重启/停用后回到静态视图。
        variables.putAll(extractionService.snapshot(scenario.getId()));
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
        List<ScenarioRequest.Item> chosen = chooseItems(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, environment.getId(), chosen);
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
        List<ScenarioRequest.Item> chosen = chooseItems(request.items());
        List<Map<String, Object>> items = snapshotItems(projectId, scenario.getEnvironmentId(), chosen);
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
        extractionService.clear(scenario.getId());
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
            items.add(new ScenarioView.Item(
                    ruleId,
                    textOf(item.get("method")),
                    textOf(item.get("path")),
                    textOf(item.get("caseName")),
                    textOf(item.get("ruleName")),
                    rule == null ? null : rule.isEnabled(),
                    rule == null ? null
                            : rule.getExpiresAt() != null && !rule.getExpiresAt().isAfter(now),
                    extracts));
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
