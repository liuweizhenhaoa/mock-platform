package com.example.mockplatform.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

/**
 * 场景化 Case 组合（backlog #2 / R21）：把同一环境里「若干接口各选一个 Case」打包成一个可整套
 * 切换的场景。场景本身不复制任何规则——成员存的是「Case 规则 id + 当时的 method/path/caseName
 * 快照」，运行时只在请求没有显式带 {@code X-Mock-Case} 头时按生效场景注入 Case 名，再走原有
 * 规则匹配（显式头永远优先，未知 Case 自然回落兜底）。
 *
 * <p>与冻结的 {@code X-Mock-Scenario} 请求头机制（docs/contract/closed-loop.md §3.4，trade 演示的
 * 异常规则）是两套东西：那套是「调用方带场景头选规则」，这里是「平台侧记住每个环境当前用哪套
 * Case」，互不取代。</p>
 *
 * <p>{@code variablesJson} 是为后续「跨接口状态联动」（变量抽取/注入）预留的结构，本轮运行时
 * 不读取；见 DEVELOPMENT.md §3.16。</p>
 */
@Entity
@Table(name = "mock_scenarios",
        indexes = @Index(name = "idx_scenario_project_env", columnList = "project_id,environment_id"))
@Getter
@Setter
@NoArgsConstructor
public class MockScenario extends Auditable {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "project_id", nullable = false)
    private Long projectId;

    /** 场景绑定单一环境：它的 Case 成员就是该环境规则表里的带标记规则。 */
    @Column(name = "environment_id", nullable = false)
    private Long environmentId;

    @Column(nullable = false, length = 128)
    private String name;

    @Column(length = 512)
    private String description;

    /**
     * JSON 数组：[{"ruleId":1,"method":"POST","path":"/pay","caseName":"card-declined",
     * "ruleName":"支付失败"}]。ruleId 是权威成员键，其余字段是保存时的展示快照。
     */
    @Column(name = "items_json", nullable = false, columnDefinition = "text")
    private String itemsJson;

    /** 场景静态变量（R22 起参与运行时渲染）；null 表示未定义。 */
    @Column(name = "variables_json", columnDefinition = "text")
    private String variablesJson;

    /** 步骤编排（R26）：{"mode":"free|ordered","loop":true}；null 等价 free 且不循环。 */
    @Column(name = "orchestration_json", columnDefinition = "text")
    private String orchestrationJson;

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
