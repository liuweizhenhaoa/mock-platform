package com.example.mockplatform.service;

import com.example.mockplatform.dto.HttpRuleRequest;
import com.example.mockplatform.dto.ProjectRequest;
import com.example.mockplatform.dto.ScenarioRequest;
import com.example.mockplatform.dto.ScenarioView;
import com.example.mockplatform.entity.Environment;
import com.example.mockplatform.entity.HttpMockRule;
import com.example.mockplatform.entity.Project;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 示例项目（R34）：一键生成一个能直接演示的「电商下单链路」项目——9 条 HTTP 规则覆盖动态模板
 * （random.uuid / now / seq）、多 Case（X-Mock-Case: success / declined）与兜底、通配路径、延迟，
 * 外加一个可启用的场景。规则刻意不产生重复 / 遮蔽，规则分析里的重复规则检测应为「未发现」。
 * 重复调用总是新建一个带后缀编码的项目，不修改已有项目。
 */
@Service
public class SampleProjectService {

    static final String BASE_CODE = "sample-shop";
    static final String PROJECT_NAME = "示例项目：电商下单链路";
    static final String PROJECT_DESCRIPTION = "一键生成的示例项目：登录、商品、下单、支付多 Case、通配与延迟，附带一个场景";

    private final ProjectService projectService;
    private final HttpRuleService httpRuleService;
    private final ScenarioService scenarioService;
    private final ObjectMapper objectMapper;

    public SampleProjectService(ProjectService projectService,
                                HttpRuleService httpRuleService,
                                ScenarioService scenarioService,
                                ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.httpRuleService = httpRuleService;
        this.scenarioService = scenarioService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public Map<String, Object> createSample(String actor) {
        String code = uniqueCode();
        Project project = projectService.create(
                new ProjectRequest(code, PROJECT_NAME, PROJECT_DESCRIPTION), actor);
        Long projectId = project.getId();
        Environment env = projectService.getDefaultEnvironment(projectId);
        Long envId = env.getId();

        List<Map<String, Object>> ruleViews = new ArrayList<>();
        HttpMockRule login = createRule(projectId, envId, "登录成功", "/api/auth/login", "POST", 10,
                "{\"code\":0,\"data\":{\"token\":\"{{random.uuid}}\",\"expiresAt\":\"{{now}}\",\"user\":{\"id\":\"u-1001\",\"name\":\"示例用户\"}}}",
                null, null);
        addRuleView(ruleViews, login, "动态模板 random.uuid / now");

        HttpMockRule products = createRule(projectId, envId, "商品列表", "/api/products", "GET", 5,
                "{\"code\":0,\"data\":[{\"id\":\"P-1001\",\"name\":\"机械键盘\",\"price\":399},{\"id\":\"P-1002\",\"name\":\"人体工学椅\",\"price\":1299}]}",
                null, null);
        addRuleView(ruleViews, products, "列表响应");

        HttpMockRule createOrder = createRule(projectId, envId, "创建订单", "/api/orders", "POST", 10,
                "{\"code\":0,\"data\":{\"orderId\":\"ORD-{{seq}}\",\"status\":\"CREATED\",\"amount\":399}}",
                null, null);
        addRuleView(ruleViews, createOrder, "递增序号 seq");

        HttpMockRule queryOrder = createRule(projectId, envId, "查询订单", "/api/orders/{orderId}", "GET", 10,
                "{\"code\":0,\"data\":{\"orderId\":\"ORD-1001\",\"status\":\"CREATED\",\"amount\":399}}",
                null, null);
        addRuleView(ruleViews, queryOrder, "路径变量 {orderId}");

        HttpMockRule paySuccess = createRule(projectId, envId, "支付成功（Case success）", "/api/pay", "POST", 10,
                "{\"code\":0,\"data\":{\"payStatus\":\"SUCCESS\",\"orderId\":\"ORD-1001\"}}",
                "success", null);
        addRuleView(ruleViews, paySuccess, "X-Mock-Case: success");

        HttpMockRule payDeclined = createRule(projectId, envId, "支付失败（Case declined）", "/api/pay", "POST", 9,
                "{\"code\":1001,\"message\":\"银行卡余额不足\"}",
                "declined", null);
        addRuleView(ruleViews, payDeclined, "X-Mock-Case: declined");

        HttpMockRule payDefault = createRule(projectId, envId, "支付默认兜底", "/api/pay", "POST", 1,
                "{\"code\":0,\"data\":{\"payStatus\":\"PENDING\"}}",
                null, null);
        addRuleView(ruleViews, payDefault, "未带 X-Mock-Case 时的默认响应");

        HttpMockRule recommend = createRule(projectId, envId, "推荐位（通配）", "/api/recommend/**", "GET", 5,
                "{\"code\":0,\"data\":{\"items\":[{\"sku\":\"P-1001\",\"reason\":\"猜你喜欢\"}]}}",
                null, null);
        addRuleView(ruleViews, recommend, "通配路径 /**");

        HttpMockRule coupons = createRule(projectId, envId, "优惠券（延迟 300ms）", "/api/coupons", "GET", 5,
                "{\"code\":0,\"data\":[]}",
                null, 300);
        addRuleView(ruleViews, coupons, "延迟 300ms");

        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("orderId", "ORD-1001");
        ScenarioView scenario = scenarioService.create(projectId, env, new ScenarioRequest(
                envId,
                "下单支付成功",
                "启用后 /api/pay 走支付成功响应；停用后在场景切换页改回默认兜底。",
                List.of(new ScenarioRequest.Item(paySuccess.getId(), null, null)),
                variables,
                null));

        Map<String, Object> environment = new LinkedHashMap<>();
        environment.put("id", envId);
        environment.put("code", env.getCode());
        environment.put("name", env.getName());

        Map<String, Object> scenarioView = new LinkedHashMap<>();
        scenarioView.put("id", scenario.id());
        scenarioView.put("name", scenario.name());
        scenarioView.put("active", scenario.active());
        scenarioView.put("ruleId", paySuccess.getId());

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("rules", ruleViews.size());
        counts.put("caseRules", 2);
        counts.put("scenarios", 1);

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("mockBase", "/mock/" + code);
        entry.put("envHeader", "X-Mock-Env: " + env.getCode());
        entry.put("caseHeader", "X-Mock-Case: success");

        List<String> nextSteps = List.of(
                "用 curl 请求 /mock/" + code + "/api/products（请求头 X-Mock-Env: " + env.getCode() + "）直接看到商品列表",
                "POST /mock/" + code + "/api/auth/login 看动态模板 {{random.uuid}} 与 {{now}} 每次变化",
                "POST /mock/" + code + "/api/pay 对比三种结果：不带 X-Mock-Case 走默认兜底 PENDING，带 success 返回 SUCCESS，带 declined 返回余额不足",
                "到「场景切换」页启用「下单支付成功」，再请求 /api/pay 不带头也会返回 SUCCESS",
                "到「规则分析」→「重复规则检测」确认示例规则没有重复或被遮蔽");

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("project", project);
        result.put("environment", environment);
        result.put("counts", counts);
        result.put("rules", ruleViews);
        result.put("scenario", scenarioView);
        result.put("entry", entry);
        result.put("nextSteps", nextSteps);
        return result;
    }

    private void addRuleView(List<Map<String, Object>> ruleViews, HttpMockRule rule, String highlight) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("ruleId", rule.getId());
        view.put("name", rule.getName());
        view.put("method", rule.getMethod());
        view.put("path", rule.getPath());
        view.put("priority", rule.getPriority());
        view.put("highlight", highlight);
        ruleViews.add(view);
    }

    private HttpMockRule createRule(Long projectId, Long envId, String name, String path, String method,
                                    int priority, String responseBody, String caseValue, Integer delayMs) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", name);
        node.put("path", path);
        node.put("method", method);
        node.put("statusCode", 200);
        node.put("contentType", "application/json");
        node.put("responseBody", responseBody);
        node.put("priority", priority);
        node.put("enabled", true);
        node.put("permanent", true);
        node.put("environmentId", envId);
        if (caseValue != null) {
            node.putObject("matchHeaders").put("X-Mock-Case", caseValue);
        }
        if (delayMs != null) {
            node.put("delayMs", delayMs);
        }
        try {
            HttpRuleRequest request = objectMapper.treeToValue(node, HttpRuleRequest.class);
            return httpRuleService.create(projectId, request, true, "示例项目：" + name);
        } catch (Exception ex) {
            throw new IllegalStateException("示例项目创建规则失败：" + name, ex);
        }
    }

    private String uniqueCode() {
        List<String> codes = projectService.list().stream().map(Project::getCode).toList();
        if (!codes.contains(BASE_CODE)) {
            return BASE_CODE;
        }
        for (int suffix = 2; suffix < 1000; suffix++) {
            String candidate = BASE_CODE + "-" + suffix;
            if (!codes.contains(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("示例项目编码已用尽，请删除旧示例项目后重试");
    }
}
