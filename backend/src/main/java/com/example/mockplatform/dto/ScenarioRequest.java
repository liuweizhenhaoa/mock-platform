package com.example.mockplatform.dto;

import java.util.List;
import java.util.Map;

/**
 * 场景写入请求（backlog #2 / R21）。成员的权威键只有 {@code ruleId}：它必须指向同环境下
 * 一条「可切换 Case」（{@code MockCaseMarker.caseNameOf} 非空）的规则，method/path/caseName
 * 由服务端从该规则现值快照，客户端伪造无效。
 *
 * @param environmentId 场景所属环境（创建必填；更新忽略，环境不可变）
 * @param name          场景名（同环境内唯一，≤128）
 * @param description   说明（≤512）
 * @param items         成员（1–50 个，按 ruleId 去重）；可选携带响应字段抽取配置
 * @param variables     场景静态变量（R22 起参与运行时渲染，只接受字符串值）
 */
public record ScenarioRequest(
        Long environmentId,
        String name,
        String description,
        List<Item> items,
        Map<String, Object> variables) {

    /**
     * 成员抽取配置（R23）：该成员规则命中时，从渲染后的响应 Body 按 {@code from} 路径
     * （点号 + 数字下标的 JSON 路径，如 {@code data.order.id}）抽出标量，写入场景动态变量
     * {@code var}，供后续接口命中时的 {{var.x}} 读取。
     */
    public record Item(Long ruleId, List<Extract> extract) {
    }

    public record Extract(String var, String from) {
    }
}
