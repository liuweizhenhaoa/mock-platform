// 录制批量转规则（backlog #1 / R24）的纯函数：载荷构建、脱敏种类文案、跳过原因文案与校验。
// 与后端 RecordingsToRulesService 的语义一一对应，改任何一边都要跑双端门禁。

export const MAX_BATCH_CONVERSION = 200

// 幂等键字符集与后端 RecordingsToRulesService.IDEMPOTENCY_KEY_PATTERN 一致：字母数字与 . _ : -
const IDEMPOTENCY_KEY_PATTERN = /^[A-Za-z0-9._:-]{1,128}$/

// 为一次「预检 → 提交」意图生成幂等键：同一意图内的重试（网络超时后再次点确认）复用同一个键，
// 服务端据此回放上次结果而不重复生成；重新预检则换新键。
export function newIdempotencyKey() {
  const rand = Math.random().toString(36).slice(2, 10)
  return `r2r-${Date.now().toString(36)}-${rand}`
}

export function isValidIdempotencyKey(key) {
  return typeof key === 'string' && IDEMPOTENCY_KEY_PATTERN.test(key)
}

export const STRATEGY_OPTIONS = [
  {
    value: 'skip',
    label: '跳过已有规则（默认）',
    hint: '同 method+path+目标服务已有规则时不生成、也不改动它'
  },
  {
    value: 'overwrite',
    label: '覆盖响应（合并）',
    hint: '只替换已有规则的状态码 / Content-Type / 响应体 / 响应头；名称、匹配条件、启用状态保持不变。带响应序列或故障注入的复杂规则不会被覆盖，会在预检中标出'
  },
  {
    value: 'duplicate',
    label: '仍然新建副本',
    hint: '保留已有规则，在旁再生成一条停用草稿，供人工确认后合并'
  }
]

export const MASKING_KIND_LABELS = {
  phone: '手机号',
  idcard: '身份证号',
  card: '卡号',
  email: '邮箱',
  jwt: 'JWT 令牌',
  token: 'Bearer/Basic 凭证',
  key: '敏感字段'
}

export const REASON_TITLES = {
  NOT_AVAILABLE: '录制不可用（不存在 / 其他环境 / 已过期）',
  BATCH_DUPLICATE: '与本批内更新的录制重复',
  RESPONSE_SKIPPED: '响应体录制时被跳过（二进制或超大）',
  RESPONSE_BINARY: '响应是二进制类型，不适合转 mock',
  INVALID_PATH: '路径为空、只到站点根或超长',
  EXISTING_RULE: '已存在同 method+path+目标服务的规则',
  EXISTING_COMPLEX: '已有规则带响应序列 / 故障注入，禁止批量覆盖',
  CANDIDATE_INVALID: '生成的规则未通过校验'
}

export const ACTION_LABELS = {
  create: '新建',
  'create-duplicate': '新建副本',
  update: '覆盖响应'
}

export function maskingKindLabel(kind) {
  return MASKING_KIND_LABELS[kind] || kind || '敏感值'
}

export function reasonTitle(code) {
  return REASON_TITLES[code] || code || '已跳过'
}

export function actionLabel(action) {
  return ACTION_LABELS[action] || action || '生成'
}

// maskings: [{kind,count,where}...] → 按 kind 聚合为 [{kind,label,count}...]，保持首次出现顺序
export function summarizeMaskings(maskings) {
  const merged = new Map()
  for (const item of maskings || []) {
    const kind = item?.kind || 'key'
    const count = Number(item?.count) || 0
    const existing = merged.get(kind)
    if (existing) existing.count += count
    else merged.set(kind, { kind, label: maskingKindLabel(kind), count })
  }
  return [...merged.values()]
}

// stats.maskedKinds: {phone:3,email:1} → 「手机号×3 邮箱×1」；空返回「无需脱敏」
export function maskedKindsText(maskedKinds) {
  const entries = Object.entries(maskedKinds || {})
  if (!entries.length) return '无需脱敏'
  return entries.map(([kind, count]) => `${maskingKindLabel(kind)}×${count}`).join(' ')
}

export function selectorFromHours(hours) {
  const value = Number(hours)
  if (!Number.isFinite(value) || value <= 0) return null
  return new Date(Date.now() - value * 3600 * 1000).toISOString()
}

// 构建请求载荷。返回 { payload } 或 { error }；environmentId 必填。
// form: { mode: 'ids'|'selector', ids: number[], selector: {path,method,hours,limit}, strategy, idempotencyKey? }
export function buildToRulesPayload(form, environmentId) {
  if (!environmentId) return { error: '缺少环境信息，请先选择项目环境' }
  const strategy = STRATEGY_OPTIONS.some((option) => option.value === form?.strategy)
    ? form.strategy
    : 'skip'
  const base = { environmentId, conflictStrategy: strategy }
  const idempotencyKey = typeof form?.idempotencyKey === 'string' ? form.idempotencyKey.trim() : ''
  if (idempotencyKey) {
    if (!isValidIdempotencyKey(idempotencyKey)) {
      return { error: '幂等键只允许 1–128 位字母、数字与 . _ : - 字符' }
    }
    base.idempotencyKey = idempotencyKey
  }
  if (form?.mode === 'selector') {
    const selector = {}
    const path = String(form.selector?.path ?? '').trim()
    const method = String(form.selector?.method ?? '').trim().toUpperCase()
    if (path) selector.path = path
    if (method) selector.method = method
    const from = selectorFromHours(form.selector?.hours)
    if (from) selector.from = from
    const limit = Number(form.selector?.limit)
    if (Number.isFinite(limit) && limit > 0) {
      selector.limit = Math.min(Math.trunc(limit), MAX_BATCH_CONVERSION)
    }
    if (!Object.keys(selector).length) {
      return { error: '按条件批量选需要至少一个条件（路径包含 / 方法 / 时间窗 / 条数）' }
    }
    return { payload: { ...base, selector } }
  }
  const ids = [...new Set((form?.ids || []).map(Number).filter((n) => Number.isFinite(n) && n > 0))]
  if (!ids.length) return { error: '请先勾选至少一条录制，或切换到「按条件批量选」' }
  if (ids.length > MAX_BATCH_CONVERSION) {
    return { error: `一次最多转换 ${MAX_BATCH_CONVERSION} 条录制，请减少勾选` }
  }
  return { payload: { ...base, recordingIds: ids } }
}

// 结果统计的人话摘要，用于成功提示与结果页
export function conversionSummary(result) {
  const stats = result?.stats || {}
  const created = result?.results
    ? result.results.filter((row) => row.action === 'created').length
    : Number(stats.creates) || 0
  const updated = result?.results
    ? result.results.filter((row) => row.action === 'updated').length
    : Number(stats.updates) || 0
  const skipped = Number(stats.skipped) || result?.skipped?.length || 0
  return `新建 ${created} 条 · 覆盖 ${updated} 条 · 跳过 ${skipped} 条 · ${maskedKindsText(stats.maskedKinds)}`
}
