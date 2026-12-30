/**
 * 场景切换页（backlog #2 / R21）的纯读逻辑：把「场景成员」和当前环境的接口/Case 视图对齐。
 *
 * 场景在平台侧是一份 ruleId 快照（itemsJson），规则改名、停用、删除后快照不会跟着变——
 * 这正是「整套切换」要容忍的现实。这里的函数负责把这份现实翻译成页面能直接渲染的形状：
 * 编辑回填时哪些成员仍然可勾、哪些已经掉出候选，以及列表页每行的成员健康摘要。
 * 放在纯模块而不是模板里，是为了让这套判定可以单测（scenarios.test.js），和后端
 * ScenarioService 的注入语义（停用/过期成员自然失效）保持同一份口径。
 */

/** 与 endpointCases.js 的 endpointKey 同构：`METHOD PATH`，method 大写、path 去空白。 */
export function scenarioMemberKey(item) {
  return `${String(item?.method || 'GET').toUpperCase()} ${String(item?.path || '').trim()}`
}

/**
 * 用当前环境的接口视图（groupByEndpoint 的产物）回填编辑器的勾选状态。
 *
 * 成员规则可能已被删除、换环境或改得不再是可切换 Case：这些不再出现在 `picks` 里，
 * 而是收进 `detached` 供页面提示「N 个成员已失效」。命中判断以 ruleId 为准并核对
 * Case 名，避免规则改 path 后旧快照悄悄勾到别的接口。
 */
export function selectionFromItems(items, endpoints) {
  const picks = {}
  const detached = []
  const byId = new Map()
  for (const endpoint of endpoints || []) {
    for (const entry of endpoint.cases || []) {
      if (entry.switchable) byId.set(Number(entry.id), { endpoint, entry })
    }
  }
  for (const item of items || []) {
    const hit = byId.get(Number(item?.ruleId))
    if (hit && (item?.caseName == null || hit.entry.name === item.caseName)) {
      picks[hit.endpoint.key] = Number(item.ruleId)
    } else {
      detached.push(item)
    }
  }
  return { picks, detached }
}

/** 勾选表 → 保存载荷的 items（保持接口维度，每接口恰好一个 ruleId）。 */
export function itemsFromPicks(picks) {
  return Object.values(picks || {})
    .filter((ruleId) => ruleId != null && ruleId !== '')
    .map((ruleId) => ({ ruleId: Number(ruleId) }))
}

export function pickCount(picks) {
  return Object.values(picks || {}).filter((ruleId) => ruleId != null && ruleId !== '').length
}

/**
 * 列表/横幅用的成员健康摘要：正常、停用、过期、掉出候选（detached 由调用方传入，
 * 因为「掉出」需要当前接口视图才能判断，纯数据侧只知道 enabled/expired 两个标记）。
 */
export function memberHealth(items, detachedCount = 0) {
  const rows = items || []
  let disabled = 0
  let expired = 0
  for (const item of rows) {
    if (item?.expired) expired += 1
    else if (!item?.enabled) disabled += 1
  }
  return { total: rows.length, disabled, expired, detached: detachedCount }
}

/** 健康摘要的一句话措辞；全正常时返回空串（页面据此只显示「N 个接口」）。 */
export function memberHealthText(health) {
  const parts = []
  if (health.disabled) parts.push(`${health.disabled} 个已停用`)
  if (health.expired) parts.push(`${health.expired} 个已过期`)
  if (health.detached) parts.push(`${health.detached} 个已失效`)
  return parts.join(' · ')
}
