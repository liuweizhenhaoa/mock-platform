package com.example.mockplatform.service;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景动态变量存储（backlog #2 / R23）：「从上一个接口命中响应抽取的字段值」按场景 id 存在内存里，
 * 供后续接口命中时以 {{var.x}} 读取——这就是跨接口状态联动的运行时载体。
 *
 * <p>刻意不落库：抽取值是场景激活期间的**瞬时联动状态**，不是用户配置。重启进程、场景停用/删除/
 * 重新启用都会把它清空，回到「只有静态变量」的世界；文档（DEVELOPMENT.md §3.16）写明了这一点。
 * 相比落库，内存形态没有陈旧窗口，也不需要迁移新表，符合本轮「最小可靠切片」的取舍。</p>
 */
@Service
public class ScenarioExtractionService {

    /** 单场景动态变量上限：与静态变量同口径，防止抽取配置失控时把堆撑大。 */
    public static final int MAX_EXTRACTED_VARIABLES = 50;

    private final Map<Long, Map<String, String>> byScenario = new ConcurrentHashMap<>();

    /** 记录一次抽取；超过上限的新名字被拒绝（返回 false），已存在名字覆盖旧值。 */
    public boolean put(Long scenarioId, String name, String value) {
        if (scenarioId == null || name == null || value == null) {
            return false;
        }
        Map<String, String> store = byScenario.computeIfAbsent(scenarioId, k -> new ConcurrentHashMap<>());
        synchronized (store) {
            if (!store.containsKey(name) && store.size() >= MAX_EXTRACTED_VARIABLES) {
                return false;
            }
            store.put(name, value);
        }
        return true;
    }

    /** 当前动态变量快照（不可变副本）；无记录返回空 Map。 */
    public Map<String, String> snapshot(Long scenarioId) {
        if (scenarioId == null) {
            return Map.of();
        }
        Map<String, String> store = byScenario.get(scenarioId);
        return store == null || store.isEmpty() ? Map.of() : Map.copyOf(store);
    }

    /** 场景停用/删除/重新启用时清空联动状态，保证「启用即从干净状态开始」。 */
    public void clear(Long scenarioId) {
        if (scenarioId != null) {
            byScenario.remove(scenarioId);
        }
    }
}
