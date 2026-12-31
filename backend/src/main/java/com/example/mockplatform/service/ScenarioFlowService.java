package com.example.mockplatform.service;

import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 场景步骤编排运行时游标（R26，ordered 模式）：按场景 id 记录「下一步期望命中的成员下标」。
 *
 * <p>与 {@link ScenarioExtractionService} 同口径：游标是场景激活期间的瞬时运行态，不落库。
 * 启用、停用、删除、重新编辑场景都会清空，重启后从第 1 步重新开始。</p>
 *
 * <p>并发取舍：游标读写是进程内粗粒度操作，同一场景的并发请求可能同时读到旧游标（两者都按当前
 * 期望步判定）；单实例、顺序联调是设计前提，多实例不共享（与抽取动态变量一致）。</p>
 */
@Service
public class ScenarioFlowService {

    private final Map<Long, Integer> cursors = new ConcurrentHashMap<>();

    /** 当前期望命中的步骤下标（0 基）；未开始或已清空时为 0。 */
    public int cursor(Long scenarioId) {
        if (scenarioId == null) {
            return 0;
        }
        Integer value = cursors.get(scenarioId);
        return value == null || value < 0 ? 0 : value;
    }

    /** 推进/回绕游标（只在期望步真正命中后调用）。 */
    public void setCursor(Long scenarioId, int cursor) {
        if (scenarioId != null) {
            cursors.put(scenarioId, Math.max(0, cursor));
        }
    }

    /** 清空场景游标，保证「重新启用从第 1 步开始」。 */
    public void clear(Long scenarioId) {
        if (scenarioId != null) {
            cursors.remove(scenarioId);
        }
    }
}
