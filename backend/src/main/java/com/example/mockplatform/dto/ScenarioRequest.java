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
 * @param items         成员（1–50 个，按 ruleId 去重）
 * @param variables     预留：跨接口变量联动定义，当前仅原样存储，运行时不读取
 */
public record ScenarioRequest(
        Long environmentId,
        String name,
        String description,
        List<Item> items,
        Map<String, Object> variables) {

    public record Item(Long ruleId) {
    }
}
