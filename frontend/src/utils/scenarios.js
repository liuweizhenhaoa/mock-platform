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

/** 勾选表 → 保存载荷的 items（保持接口维度，每接口恰好一个 ruleId；不带抽取配置的旧调用形态）。 */
export function itemsFromPicks(picks) {
  return buildItems(picks).items
}

/**
 * 勾选表 + 每成员的抽取行 → 保存载荷 items（R23）。抽取按 ruleId 关联，非法行立即报错；
 * 全场景抽取总量受 MAX_EXTRACTED_VARIABLES 约束（与后端 chooseItems 同口径）。
 * 返回 {items, error}，error 非空时不保存。
 */
export function buildItems(picks, extractsByRule = {}, whensByRule = {}, order = []) {
  const items = []
  let total = 0
  // 顺序（R26）：order 是「已勾选接口 key」的顺序数组；未在 order 里的已勾选接口按原顺序补在末尾。
  const pickedKeys = Object.keys(picks || {}).filter((key) => picks[key] != null && picks[key] !== '')
  const orderedKeys = []
  const seenKeys = new Set()
  for (const key of order || []) {
    if (pickedKeys.includes(key) && !seenKeys.has(key)) {
      seenKeys.add(key)
      orderedKeys.push(key)
    }
  }
  for (const key of pickedKeys) {
    if (!seenKeys.has(key)) {
      seenKeys.add(key)
      orderedKeys.push(key)
    }
  }
  for (const key of orderedKeys) {
    const ruleId = Number(picks[key])
    const { extract, error } = rowsToExtracts(extractsByRule[ruleId])
    if (error) return { items: null, error }
    total += extract.length
    if (total > MAX_EXTRACTED_VARIABLES) {
      return { items: null, error: `全场景的响应字段抽取不能超过 ${MAX_EXTRACTED_VARIABLES} 个变量。` }
    }
    const { when, error: whenError } = validateWhenRow(whensByRule[ruleId])
    if (whenError) return { items: null, error: whenError }
    const item = { ruleId }
    if (extract.length) item.extract = extract
    if (when) item.when = when
    items.push(item)
  }
  return { items, error: '' }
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

// ---------------------------------------------------------------- 场景变量（R22）

/** 与后端 ScenarioService.VARIABLE_NAME_PATTERN 同口径，别处改动要同步。 */
export const VARIABLE_NAME_RE = /^[A-Za-z_][A-Za-z0-9_.-]{0,63}$/
export const MAX_VARIABLES = 50
export const MAX_VARIABLE_VALUE_LENGTH = 2048

/** 场景对象里的 variables（可能为 null）→ 编辑器行数组。 */
export function varsToRows(vars) {
  return Object.entries(vars || {}).map(([name, value]) => ({ name, value: String(value ?? '') }))
}

/**
 * 编辑器行数组 → 保存载荷的 variables 对象。全空行忽略；名字非法/重复/超长立刻报错，
 * 让页面在前端就拦住，而不是等后端 400。返回值 {vars, error}，error 非空时不保存。
 */
export function rowsToVars(rows) {
  const vars = {}
  for (const row of rows || []) {
    const name = String(row?.name || '').trim()
    const value = row?.value == null ? '' : String(row.value)
    if (!name && !value) continue
    if (!name) return { vars: null, error: '变量行需要填写名称（或删除该行）。' }
    if (!VARIABLE_NAME_RE.test(name)) {
      return {
        vars: null,
        error: `变量名「${name}」不合法：需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64。`,
      }
    }
    if (Object.prototype.hasOwnProperty.call(vars, name)) {
      return { vars: null, error: `变量「${name}」重复定义。` }
    }
    if (value.length > MAX_VARIABLE_VALUE_LENGTH) {
      return { vars: null, error: `变量「${name}」的值不能超过 ${MAX_VARIABLE_VALUE_LENGTH} 字符。` }
    }
    vars[name] = value
  }
  if (Object.keys(vars).length > MAX_VARIABLES) {
    return { vars: null, error: `场景变量不能超过 ${MAX_VARIABLES} 个。` }
  }
  return { vars, error: '' }
}

// ---------------------------------------------------------------- 响应字段抽取（R23）

/** 与后端 JsonPathLite.PATH_PATTERN 同口径：点号字段 + 数字下标，无通配/过滤/表达式。 */
export const EXTRACT_PATH_RE = /^[A-Za-z_][A-Za-z0-9_-]*(\.[A-Za-z_][A-Za-z0-9_-]*|\[\d{1,6}\])*$/
export const MAX_EXTRACT_PATH_LENGTH = 256
export const MAX_EXTRACTS_PER_ITEM = 10
/** 全场景抽取变量总量，与后端 ScenarioExtractionService.MAX_EXTRACTED_VARIABLES 同口径。 */
export const MAX_EXTRACTED_VARIABLES = 50

/** 场景视图 item.extract → 编辑器行数组（回填用）。 */
export function extractsToRows(extract) {
  return (extract || []).map((row) => ({
    var: String(row?.var ?? ''),
    from: String(row?.from ?? ''),
  }))
}

/**
 * 编辑器行数组 → 成员的 extract 载荷，口径对齐后端 validateExtracts：空行（两格都没填）容忍
 * 跳过；变量名与静态变量同口径；路径必须匹配 EXTRACT_PATH_RE 且 ≤256 字符；同成员不重名；
 * 条数 ≤10。返回 {extract, error}，error 非空时不保存。
 */
export function rowsToExtracts(rows) {
  const out = []
  const seen = new Set()
  for (const row of rows || []) {
    const name = String(row?.var ?? '').trim()
    const from = String(row?.from ?? '').trim()
    if (!name && !from) continue
    if (!name) return { extract: null, error: '抽取行需要填写目标变量名（或删除该行）。' }
    if (!VARIABLE_NAME_RE.test(name)) {
      return {
        extract: null,
        error: `抽取变量名「${name}」不合法：需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64。`,
      }
    }
    if (from.length > MAX_EXTRACT_PATH_LENGTH || !EXTRACT_PATH_RE.test(from)) {
      return {
        extract: null,
        error: `变量「${name}」的抽取路径不合法：需为点号字段与数字下标组合，如 data.order.id 或 items[0].sku。`,
      }
    }
    if (seen.has(name)) return { extract: null, error: `抽取变量「${name}」重复定义。` }
    seen.add(name)
    out.push({ var: name, from })
    if (out.length > MAX_EXTRACTS_PER_ITEM) {
      return { extract: null, error: `单个成员的响应字段抽取不能超过 ${MAX_EXTRACTS_PER_ITEM} 条。` }
    }
  }
  return { extract: out, error: '' }
}

/** 场景行（view items）里的抽取总条数：列表卡片与生效横幅的摘要用。 */
export function extractCount(items) {
  return (items || []).reduce((total, item) => total + ((item?.extract || []).length), 0)
}

// ---------------------------------------------------------------- 步骤编排与条件（R26）

/** 与后端 ScenarioService.CONDITION_OPS 同口径。 */
export const CONDITION_OPS = [
  { value: 'equals', label: '等于', needsValue: true },
  { value: 'notEquals', label: '不等于', needsValue: true },
  { value: 'exists', label: '存在（有值）', needsValue: false },
  { value: 'notExists', label: '不存在', needsValue: false }
]

export const MAX_CONDITION_VALUE_LENGTH = 2048

export function conditionOpNeedsValue(op) {
  return Boolean(CONDITION_OPS.find((item) => item.value === op)?.needsValue)
}

/** 场景/成员条件 → 编辑器行（回填用）。 */
export function whenToRow(when) {
  if (!when?.var) return { var: '', op: 'equals', value: '' }
  return {
    var: String(when.var || ''),
    op: CONDITION_OPS.some((item) => item.value === when.op) ? when.op : 'equals',
    value: when.value == null ? '' : String(when.value)
  }
}

/**
 * 编辑器条件行 → 保存载荷的 when。口径对齐后端 validateCondition：
 * 未填写（变量空 + 默认算子 + 值空）视作无条件；变量名同变量口径；算子白名单；
 * equals/notEquals 需要比较值（≤2048）；exists/notExists 丢弃比较值。返回 {when, error}。
 */
export function validateWhenRow(row) {
  if (!row) return { when: null, error: '' }
  const name = String(row.var ?? '').trim()
  const op = String(row.op ?? '').trim() || 'equals'
  const value = row.value == null ? '' : String(row.value)
  if (!name && op === 'equals' && !value) return { when: null, error: '' }
  if (!name) return { when: null, error: '成员条件需要填写变量名（或清空该条件）。' }
  if (!VARIABLE_NAME_RE.test(name)) {
    return {
      when: null,
      error: `条件变量名「${name}」不合法：需以字母或下划线开头，仅含字母/数字/_.-，长度 1–64。`
    }
  }
  if (!CONDITION_OPS.some((item) => item.value === op)) {
    return { when: null, error: `条件算子「${op}」不支持：只支持 equals / notEquals / exists / notExists。` }
  }
  if (!conditionOpNeedsValue(op)) return { when: { var: name, op }, error: '' }
  if (value.length > MAX_CONDITION_VALUE_LENGTH) {
    return { when: null, error: `条件比较值不能超过 ${MAX_CONDITION_VALUE_LENGTH} 字符。` }
  }
  return { when: { var: name, op, value }, error: '' }
}

/** 场景对象的 orchestration → 编辑器状态（缺省 free / 不循环）。 */
export function orchestrationFromScenario(row) {
  const mode = row?.orchestration?.mode === 'ordered' ? 'ordered' : 'free'
  return { mode, loop: mode === 'ordered' && Boolean(row?.orchestration?.loop) }
}

/** 编辑器编排状态 → 载荷字段；非法组合（free + loop / 未知模式）本地拦截。返回 {orchestration, error}。 */
export function orchestrationPayload(mode, loop) {
  const normalized = mode === 'ordered' ? 'ordered' : mode === 'free' || !mode ? 'free' : null
  if (!normalized) return { orchestration: null, error: `不支持的编排模式「${mode}」。` }
  if (normalized === 'free') {
    if (loop) return { orchestration: null, error: '循环只支持「按步骤顺序」模式。' }
    return { orchestration: null, error: '' }
  }
  return { orchestration: { mode: 'ordered', loop: Boolean(loop) }, error: '' }
}

/** 卡片/横幅摘要文案：自由模式返回空串（页面据此只显示成员数）。 */
export function orchestrationSummary(row) {
  if (row?.orchestration?.mode !== 'ordered') return ''
  return row.orchestration.loop ? '顺序编排 · 循环' : '顺序编排'
}

/** 成员条件计数：列表卡片与横幅备注用。 */
export function conditionCount(items) {
  return (items || []).filter((item) => item?.when?.var).length
}

/** 成员条件的一句话文案：equals → 「tier 等于 gold」；exists → 「orderId 存在」。 */
export function conditionText(when) {
  if (!when?.var) return ''
  const labels = {
    equals: '等于',
    notEquals: '不等于',
    exists: '存在',
    notExists: '不存在'
  }
  const opText = labels[when.op] || when.op
  if (!conditionOpNeedsValue(when.op)) return `${when.var} ${opText}`
  return `${when.var} ${opText} ${when.value ?? ''}`.trim()
}
