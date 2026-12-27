/**
 * Pure helpers for the Batch Mock wizard. Kept framework-free so the same rules are covered by
 * vitest and reused by the wizard / list batch dialogs.
 */

import { describeFault, faultInjectionError } from './ruleFields.js'

export const DEFAULT_UNIFORM_BODY = '{"code":0,"message":"ok","data":{}}'
export const DEFAULT_STATUS_CODE = 200
export const ROOT_CATCH_ALL_MESSAGE = '不支持根级通配，会吞掉整站所有接口'
export const ROOT_REWRITE_SUGGESTIONS = ['改为 /api/**', '改为 /api/pay/**']
export const ROOT_CATCH_ALL_HINT = '想覆盖全部接口请用「从文档导入」。'
export const WIDE_PREFIX_WARNING = (prefix) =>
  `前缀 ${prefix} 比较宽，会覆盖该前缀下所有接口；如只想 Mock 某组接口建议再细分一层。`
export const MAX_PREFIX_LENGTH = 200
export const CONDITION_SOURCES = ['HEADER', 'QUERY', 'BODY']
export const CONDITION_OPERATORS = ['equals', 'notEquals', 'contains', 'regex', 'exists', 'notExists']
export const RESPONSE_STRATEGIES = [
  { value: 'uniform', label: '统一响应体', summary: '所有规则使用同一套状态码与 JSON 响应体' },
  { value: 'openapi', label: '按 OpenAPI 文档批量生成', summary: '每个接口按文档示例生成一条精确规则' },
  { value: 'recorded', label: '从最近请求录制生成', summary: '按最近 24 小时的调用记录生成精确规则' }
]

function cleanText(value) {
  return typeof value === 'string' ? value.trim() : ''
}

function ensureLeadingSlash(path) {
  const text = cleanText(path)
  if (!text) return ''
  return text.startsWith('/') ? text : `/${text}`
}

function stripTrailingSlashes(value) {
  let end = value.length
  while (end > 1 && value.charAt(end - 1) === '/') end -= 1
  return value.slice(0, end)
}

export function isRootCatchAllPath(raw) {
  const text = cleanText(raw)
  if (!text) return true
  const path = ensureLeadingSlash(text)
  const first = path.split('/').filter(Boolean)[0] || ''
  if (!first) return true
  if (first === '*' || first === '**') return true
  return first.length > 2 && first.startsWith('{') && first.endsWith('}')
}

export function isWildcardRulePath(path) {
  const text = cleanText(path)
  if (!text) return false
  return text.split('/').some((segment) => {
    if (!segment) return false
    if (segment === '*' || segment === '**') return true
    return segment.startsWith('{') && segment.endsWith('}')
  })
}

export function wildcardPathForPrefix(prefix) {
  const normalized = stripTrailingSlashes(ensureLeadingSlash(prefix))
  return normalized.endsWith('/') ? `${normalized}**` : `${normalized}/**`
}

/**
 * Normalize the literal path prefix used by "按路径前缀": trim, add a leading slash, collapse
 * duplicate slashes, drop trailing slash and a trailing /** / * / ** wildcard suffix, then reject
 * root catch-alls, query/hash, placeholders and illegal characters.
 */
export function normalizePrefixInput(raw) {
  const original = cleanText(raw)
  if (!original) {
    return { ok: false, error: '请先填写路径前缀', normalized: '', wildcard: '', changed: false, suggestions: [] }
  }
  if (original.includes('?') || original.includes('#')) {
    return {
      ok: false,
      error: '路径前缀不能包含查询参数（?）或片段（#），请只填写路径部分',
      normalized: '',
      wildcard: '',
      changed: false,
      suggestions: []
    }
  }
  if (/[\s]/.test(original)) {
    return { ok: false, error: '路径前缀不能包含空白字符', normalized: '', wildcard: '', changed: false, suggestions: [] }
  }
  let text = original.replace(/\/+/g, '/')
  text = ensureLeadingSlash(text)
  text = stripTrailingSlashes(text)
  for (;;) {
    const before = text
    if (text.endsWith('/**')) text = text.slice(0, -3)
    else if (text.endsWith('/*')) text = text.slice(0, -2)
    else if (text.endsWith('**')) text = text.slice(0, -2)
    text = stripTrailingSlashes(text)
    if (text === before) break
  }
  if (!text) text = '/'
  if (isRootCatchAllPath(text)) {
    return {
      ok: false,
      isRootCatchAll: true,
      error: ROOT_CATCH_ALL_MESSAGE,
      hint: ROOT_CATCH_ALL_HINT,
      suggestions: [...ROOT_REWRITE_SUGGESTIONS],
      normalized: '',
      wildcard: '',
      changed: false
    }
  }
  if (text.length > MAX_PREFIX_LENGTH) {
    return {
      ok: false,
      error: `路径前缀不能超过 ${MAX_PREFIX_LENGTH} 个字符（当前 ${text.length} 个）`,
      normalized: '',
      wildcard: '',
      changed: false,
      suggestions: []
    }
  }
  const segments = text.slice(1).split('/')
  for (const segment of segments) {
    if (!segment) continue
    if (/[*{}]/.test(segment)) {
      return {
        ok: false,
        error: '路径前缀只支持字面路径段，不支持通配符或占位符（如 * / {id}）；按接口生成请改用「选接口清单」',
        normalized: '',
        wildcard: '',
        changed: false,
        suggestions: []
      }
    }
    if (/[\\"<>|]/.test(segment)) {
      return {
        ok: false,
        error: '路径前缀包含非法字符，请只填写接口的真实路径前缀',
        normalized: '',
        wildcard: '',
        changed: false,
        suggestions: []
      }
    }
  }
  const changed = text !== original
  const singleSegment = text.slice(1).split('/').length === 1
  return {
    ok: true,
    normalized: text,
    wildcard: wildcardPathForPrefix(text),
    changed,
    warning: singleSegment ? WIDE_PREFIX_WARNING(text) : '',
    error: '',
    suggestions: []
  }
}

/** Inline validation for the single-rule editor path field (root catch-all refused up front). */
export function singleRulePathError(raw) {
  const text = cleanText(raw)
  if (!text) return '路径必填，例如 /pay'
  const normalized = ensureLeadingSlash(text)
  if (isRootCatchAllPath(normalized)) {
    return `${ROOT_CATCH_ALL_MESSAGE}。请改为具体前缀，例如 /api/** 或 /api/pay/**`
  }
  return ''
}

/**
 * Open "加精确例外" on a wildcard rule: prefill a concrete prefix inside the wildcard.
 * `/api/pay/**` -> `/api/pay/`; `/api/users/*` -> `/api/users/`.
 */
export function exactExceptionPrefix(wildcardPath) {
  let path = ensureLeadingSlash(wildcardPath)
  path = stripTrailingSlashes(path)
  if (path.endsWith('/**')) path = path.slice(0, -3)
  else if (path.endsWith('/*')) path = path.slice(0, -2)
  else if (path.endsWith('**')) path = path.slice(0, -2)
  path = stripTrailingSlashes(path)
  if (!path || path === '/') return '/'
  return `${path}/`
}

export function exactExceptionPreview(wildcardPath, concretePath) {
  const original = ensureLeadingSlash(cleanText(wildcardPath))
  const target = ensureLeadingSlash(cleanText(concretePath)) || exactExceptionPrefix(original)
  return `原命中 ${original} → 保存后命中 ${target}`
}

// ------------------------------------------------------------------ conditions

export function makeConditionRow(overrides = {}) {
  return {
    source: 'HEADER',
    field: '',
    operator: 'equals',
    value: '',
    ...overrides
  }
}

export function isValidJsonPath(field) {
  const text = cleanText(field)
  if (!text) return false
  return /^\$(?:\.?[A-Za-z_][\w$-]*|\.\[[^\]]+\]|\[(?:\d+|'[^']*'|"[^"]*")\])+$/.test(text)
}

function bodyScalarValue(raw) {
  const text = String(raw ?? '').trim()
  if (!text) return { ok: true, value: null }
  try {
    const parsed = JSON.parse(text)
    if (parsed !== null && typeof parsed === 'object') {
      return { ok: false, message: 'Body 条件 value 需为 JSON 标量（不能是对象或数组）' }
    }
    return { ok: true, value: parsed }
  } catch (error) {
    if (text.startsWith('{') || text.startsWith('[') || text.startsWith('"')) {
      return { ok: false, message: 'Body 条件 value 不是合法 JSON' }
    }
    return { ok: true, value: text }
  }
}

/**
 * Validate unified condition rows: HEADER/QUERY/BODY only, key/value required, duplicate keys
 * rejected, BODY keys must be valid JSONPath and JSON-looking values must parse.
 */
export function validateConditionRows(rows = []) {
  const errors = []
  const seen = new Map()
  rows.forEach((row, index) => {
    const label = `第 ${index + 1} 行`
    if (!row) {
      errors.push({ index, message: `${label}条件为空` })
      return
    }
    const source = String(row.source || '').trim().toUpperCase()
    if (!CONDITION_SOURCES.includes(source)) {
      errors.push({
        index,
        message: `${label}来源「${row.source || ''}」需后端支持，当前不可选（仅支持 Header / Query / Body）`
      })
      return
    }
    const field = String(row.field || '').trim()
    const operator = String(row.operator || 'equals').trim()
    const value = String(row.value ?? '').trim()
    if (!field) {
      errors.push({ index, message: `${label}条件缺少 key` })
    } else if (source === 'BODY' && !isValidJsonPath(field)) {
      errors.push({ index, message: `${label} Body 条件需使用合法 JSONPath（例如 $.orderNo）` })
    }
    if (!CONDITION_OPERATORS.includes(operator)) {
      errors.push({ index, message: `${label}操作符不受支持：${operator}` })
    }
    const valueOptional = operator === 'exists' || operator === 'notExists'
    if (!valueOptional && !value) {
      errors.push({ index, message: `${label}条件缺少 value` })
    } else if (value && source === 'BODY' && !valueOptional) {
      const scalar = bodyScalarValue(value)
      if (!scalar.ok) errors.push({ index, message: `${label} ${scalar.message}` })
    } else if (value && operator === 'regex') {
      try {
        new RegExp(value)
      } catch (error) {
        errors.push({ index, message: `${label}正则表达式不合法：${error.message}` })
      }
    }
    if (field) {
      const key = `${source}:${source === 'HEADER' ? field.toLowerCase() : field}`
      if (seen.has(key)) {
        errors.push({ index, message: `条件 key 重复：${field}` })
      } else {
        seen.set(key, index)
      }
    }
  })
  return { ok: errors.length === 0, errors, message: errors[0]?.message || '' }
}

export function conditionRowsPayload(rows = []) {
  return rows.map((row) => {
    const source = String(row.source || '').trim().toUpperCase()
    const field = String(row.field || '').trim()
    const operator = String(row.operator || 'equals').trim()
    const rawValue = String(row.value ?? '').trim()
    let value = rawValue
    if (operator === 'exists' || operator === 'notExists') {
      value = null
    } else if (source === 'BODY') {
      const scalar = bodyScalarValue(rawValue)
      value = scalar.ok ? scalar.value : rawValue
    }
    return { source, field, operator, value }
  })
}

export function parseMatchConditions(raw) {
  if (Array.isArray(raw)) return raw
  if (typeof raw === 'string' && raw.trim()) {
    try {
      const parsed = JSON.parse(raw)
      return Array.isArray(parsed) ? parsed : []
    } catch (error) {
      return []
    }
  }
  return []
}

export function conditionRowsFromRule(rule) {
  return parseMatchConditions(rule?.matchConditions).map((item) =>
    makeConditionRow({
      source: String(item.source || 'HEADER').toUpperCase(),
      field: item.field || '',
      operator: item.operator || 'equals',
      value: item.value === null || item.value === undefined
        ? ''
        : (typeof item.value === 'string' ? item.value : JSON.stringify(item.value))
    }))
}

export function conditionLabel(item) {
  const sourceLabel = { HEADER: 'Header', QUERY: 'Query', BODY: 'Body' }[item.source] || item.source
  const field = item.field || ''
  const operator = item.operator || 'equals'
  const value = item.value === null || item.value === undefined ? '' : String(item.value)
  if (operator === 'exists') return `${sourceLabel} ${field} 存在`
  if (operator === 'notExists') return `${sourceLabel} ${field} 不存在`
  const op = { equals: '=', notEquals: '≠', contains: '包含', regex: '匹配' }[operator] || operator
  return `${sourceLabel} ${field} ${op} ${value}`
}

export function conditionsSummary(rowsOrConditions = []) {
  if (!rowsOrConditions.length) return '未设置统一条件'
  const normalized = rowsOrConditions[0]?.source
    ? rowsOrConditions.map((item) => ({
      source: String(item.source || '').toUpperCase(),
      field: item.field || '',
      operator: item.operator || 'equals',
      value: item.value
    }))
    : conditionRowsPayload(rowsOrConditions)
  return normalized.map(conditionLabel).join(' · ')
}

export function conditionChips(rowsOrConditions = []) {
  if (!rowsOrConditions.length) return []
  const normalized = rowsOrConditions[0]?.source
    ? rowsOrConditions
    : conditionRowsPayload(rowsOrConditions)
  return normalized.map(conditionLabel)
}

// ------------------------------------------------------------------ response body

export function validateResponseBodyJson(text) {
  const raw = String(text ?? '').trim()
  if (!raw) return '响应体不能为空'
  try {
    JSON.parse(raw)
    return ''
  } catch (error) {
    return `响应体不是合法的 JSON：${error.message}`
  }
}

export function formatJsonBody(text) {
  const raw = String(text ?? '').trim()
  if (!raw) return { ok: false, error: '响应体不能为空', text: raw }
  try {
    return { ok: true, error: '', text: JSON.stringify(JSON.parse(raw), null, 2) }
  } catch (error) {
    return { ok: false, error: `响应体不是合法的 JSON：${error.message}`, text: raw }
  }
}

// ------------------------------------------------------------------ interface sources

export function normalizeMethodValue(raw) {
  const text = cleanText(raw).toUpperCase()
  return text || 'GET'
}

function inferTag(path) {
  const segments = ensureLeadingSlash(path).split('/').filter(Boolean)
  if (!segments.length) return '根路径'
  const first = segments[0]
  if (first.startsWith('{') || first === '*' || first === '**') return '其他'
  return first
}

function pathBaseName(path) {
  const segments = ensureLeadingSlash(path).split('/').filter(Boolean)
  for (let index = segments.length - 1; index >= 0; index -= 1) {
    const segment = segments[index]
    if (!segment || segment === '*' || segment === '**') continue
    if (segment.startsWith('{') && segment.endsWith('}')) continue
    const cleaned = segment.replace(/[{}:]/g, '').replace(/[-_]+/g, ' ').trim()
    if (cleaned) return cleaned
  }
  return '接口'
}

export function interfaceKey(method, path) {
  return `${normalizeMethodValue(method)} ${ensureLeadingSlash(path)}`
}

export function dedupeInterfaces(items = []) {
  const seen = new Set()
  const result = []
  for (const item of items) {
    if (!item || !item.method || !item.path) continue
    const key = interfaceKey(item.method, item.path)
    if (seen.has(key)) continue
    seen.add(key)
    result.push({ ...item, key })
  }
  return result
}

export function interfacesFromOpenApiRows(rows = []) {
  const mapped = []
  for (const row of rows || []) {
    if (!row || !row.method || !row.path) continue
    const rule = row.rule || {}
    const path = ensureLeadingSlash(row.path)
    const method = normalizeMethodValue(row.method)
    const bodyFromDoc = typeof rule.responseBody === 'string' && rule.responseBody.trim()
      ? rule.responseBody
      : ''
    mapped.push({
      key: interfaceKey(method, path),
      method,
      path,
      name: cleanText(rule.name) || cleanText(row.name) || pathBaseName(path),
      tag: cleanText(row.tag) || inferTag(path),
      source: 'openapi',
      disabled: row.status === 'unsupported',
      statusReason: row.reason || '',
      statusCode: Number.isInteger(rule.statusCode) ? rule.statusCode : 200,
      contentType: cleanText(rule.contentType) || 'application/json',
      responseBody: bodyFromDoc || DEFAULT_UNIFORM_BODY,
      hasDocumentResponse: Boolean(bodyFromDoc),
      recorded: false
    })
  }
  return dedupeInterfaces(mapped)
}

function recordedBodyForLog(log) {
  const direct = log?.responseBody ?? log?.responseContent ?? log?.response
  if (typeof direct === 'string' && direct.trim()) return direct
  const summary = cleanText(log?.responseSummary)
  if (!summary) return DEFAULT_UNIFORM_BODY
  try {
    JSON.parse(summary)
    return summary
  } catch (error) {
    return JSON.stringify({ recordedSummary: summary })
  }
}

/**
 * Recent HTTP calls from logs. The log list only stores a response summary (no full response
 * body), so recorded rules use the summary when it is JSON or wrap it as recordedSummary; the UI
 * states this limitation explicitly instead of pretending to have replayed the original body.
 */
export function interfacesFromRecentLogs(logs = [], options = {}) {
  const now = options.now ?? Date.now()
  const windowMs = options.windowMs ?? 24 * 3600 * 1000
  const mapped = []
  for (const log of logs || []) {
    if (!log) continue
    const created = log.createdAt ? new Date(log.createdAt).getTime() : now
    if (Number.isFinite(created) && now - created > windowMs) continue
    const rawPath = cleanText(log.requestPath || log.path || '').split('?')[0].split('#')[0]
    if (!rawPath) continue
    const path = ensureLeadingSlash(rawPath)
    const method = normalizeMethodValue(log.httpMethod || log.method || 'GET')
    const name = pathBaseName(path)
    mapped.push({
      key: interfaceKey(method, path),
      method,
      path,
      name,
      tag: inferTag(path),
      source: 'recorded',
      disabled: false,
      statusCode: 200,
      contentType: 'application/json',
      responseBody: recordedBodyForLog(log),
      recorded: true,
      responseSummary: cleanText(log.responseSummary),
      lastCalledAt: log.createdAt || null
    })
  }
  return dedupeInterfaces(mapped)
}

export function defaultRuleNameForInterface(item) {
  const base = cleanText(item?.name) || pathBaseName(item?.path || '')
  const name = /mock$/i.test(base) ? base : `${base} Mock`
  return name.slice(0, 128)
}

export function groupInterfacesByTag(items = [], selectedKeys = new Set()) {
  const groups = new Map()
  for (const item of items) {
    const tag = item.tag || '未分组'
    if (!groups.has(tag)) groups.set(tag, { tag, items: [], selectedCount: 0 })
    const group = groups.get(tag)
    group.items.push(item)
    if (selectedKeys.has(item.key)) group.selectedCount += 1
  }
  return Array.from(groups.values())
}

export function filterInterfaces(items = [], keyword = '') {
  const query = cleanText(keyword).toLowerCase()
  if (!query) return items
  return items.filter((item) =>
    `${item.path} ${item.name || ''} ${item.tag || ''} ${item.method}`.toLowerCase().includes(query))
}

// ------------------------------------------------------------------ preview/create payload

export function buildPreviewPayload(state = {}) {
  const rangeType = state.rangeType === 'interfaces' ? 'interfaces' : 'prefix'
  const method = normalizeMethodValue(state.method || 'ANY')
  const conditionRows = state.conditionRows || []
  const conditions = conditionRows.length ? conditionRowsPayload(conditionRows) : null
  const strategy = state.strategy || 'uniform'
  const uniformBody = state.uniformBody ?? DEFAULT_UNIFORM_BODY
  const uniformStatus = Number(state.uniformStatusCode) || DEFAULT_STATUS_CODE
  const sharedResponse = {
    statusCode: uniformStatus,
    contentType: 'application/json',
    responseBody: strategy === 'uniform' ? uniformBody : DEFAULT_UNIFORM_BODY,
    responseHeaders: null,
    // 「响应方式」是整批共用的：服务端把 sharedResponse 的 faultInjection 落到每条新规则上。
    delayMs: Number(state.delayMs) || 0,
    faultInjection: state.faultInjection || null
  }
  const range = rangeType === 'prefix'
    ? { type: 'prefix', pathPrefix: state.normalizedPrefix || state.pathPrefix || '' }
    : {
      type: 'interfaces',
      interfaces: (state.selectedInterfaces || []).map((item) => {
        const spec = {
          method: normalizeMethodValue(item.method || method),
          path: ensureLeadingSlash(item.path),
          name: defaultRuleNameForInterface(item),
          targetHost: cleanText(item.targetHost) || null
        }
        if (strategy === 'uniform') {
          return spec
        }
        // Strategy B/C bind each interface's own response; keep the shared body as fallback for
        // OpenAPI rows that had no example.
        const body = strategy === 'openapi'
          ? (item.hasDocumentResponse === false ? DEFAULT_UNIFORM_BODY : item.responseBody)
          : (item.responseBody || DEFAULT_UNIFORM_BODY)
        return {
          ...spec,
          statusCode: Number(item.statusCode) || DEFAULT_STATUS_CODE,
          contentType: cleanText(item.contentType) || 'application/json',
          responseBody: body || DEFAULT_UNIFORM_BODY
        }
      })
    }
  return {
    environmentId: state.environmentId ?? null,
    method: rangeType === 'interfaces' && !state.method ? 'ANY' : method,
    name: cleanText(state.ruleName) || null,
    range,
    conditions,
    response: sharedResponse,
    priority: Number.isFinite(Number(state.priority)) ? Number(state.priority) : 0,
    enabled: state.enabled !== false,
    expiresAt: state.expiresAt || null,
    permanent: state.permanent !== false
  }
}

export function responseStrategyLabel(strategy) {
  return RESPONSE_STRATEGIES.find((item) => item.value === strategy)?.label || strategy
}

export function step1Blocker({ isProduction, environmentId, rangeType, prefixResult, selectedInterfaces } = {}) {
  if (isProduction) return '生产环境禁止 Mock：不会生成或启用任何规则'
  if (!environmentId) return '请选择目标环境'
  if (rangeType === 'interfaces') {
    if (!selectedInterfaces || !selectedInterfaces.length) return '至少勾选 1 个接口'
    return ''
  }
  if (!prefixResult) return '请先填写路径前缀'
  if (!prefixResult.ok) return prefixResult.error || '请先填写合法的路径前缀'
  return ''
}

export function step2Blocker({
  isProduction,
  rangeType = 'prefix',
  selectedInterfaces = [],
  strategy = 'uniform',
  conditionRows = [],
  uniformBody = DEFAULT_UNIFORM_BODY,
  delayMs = 0,
  faultInjection = null
} = {}) {
  if (isProduction) return '生产环境禁止 Mock：不会生成或启用任何规则'
  const conditionResult = validateConditionRows(conditionRows)
  if (!conditionResult.ok) return conditionResult.message
  if (strategy === 'uniform') {
    const jsonError = validateResponseBodyJson(uniformBody)
    if (jsonError) return jsonError
  }
  // 「响应方式」和响应体同级：配错就地拦下，而不是等服务端 400 再回来说。
  const faultError = faultInjectionError(faultInjection)
  if (faultError) return faultError
  const delay = Number(delayMs) || 0
  if (delay < 0 || delay > 60000) return '响应延迟需在 0-60000 ms 之间'
  if (strategy === 'openapi') {
    if (rangeType !== 'interfaces' || !selectedInterfaces.some((item) => item.source === 'openapi')) {
      return '按 OpenAPI 文档批量生成需先在「选接口清单」勾选来自文档的接口'
    }
  }
  if (strategy === 'recorded') {
    if (rangeType !== 'interfaces' || !selectedInterfaces.some((item) => item.source === 'recorded')) {
      return '从最近请求录制生成需先在「选接口清单」勾选最近调用接口'
    }
  }
  return ''
}

export function expiryToPayload(mode, customExpiresAt = null) {
  if (mode === 'custom') {
    if (!customExpiresAt) return { expiresAt: null, permanent: true }
    const time = new Date(customExpiresAt).getTime()
    if (!Number.isFinite(time)) return { expiresAt: null, permanent: true }
    return { expiresAt: new Date(time).toISOString(), permanent: false }
  }
  return { expiresAt: null, permanent: true }
}

export function expiryLabel(mode, customExpiresAt = null) {
  if (mode !== 'custom') return '永久有效'
  if (!customExpiresAt) return '永久有效'
  const date = new Date(customExpiresAt)
  if (Number.isNaN(date.getTime())) return '永久有效'
  return `${date.toLocaleString('zh-CN', { hour12: false })} 到期`
}

export function primaryActionLabel(count, enabled) {
  return enabled
    ? `生成并启用 ${count} 条规则`
    : `生成并保存为草稿（${count} 条）`
}

/**
 * 「响应方式」一句话摘要：确认页和 diff 都读它，保证预览说的与最终写进规则的字段一致
 * （延迟落 `delayMs`，超时 / 断连落 `faultInjection`，两者界面上只会二选一）。
 */
export function responseModeSummary(state = {}) {
  const delayMs = Number(state.delayMs) || 0
  const faultText = describeFault(state.faultInjection || null)
  if (faultText) return delayMs > 0 ? `${faultText} · 另延迟 ${delayMs} ms` : faultText
  return delayMs > 0 ? `慢 ${delayMs} ms 后正常返回` : '正常返回'
}

/** 路径是否落在前缀之下（等于前缀本身或位于其子层级）。 */
export function interfaceUnderPrefix(path, prefix) {
  const cleanPath = String(path || '')
  const cleanPrefix = String(prefix || '').replace(/\/+$/, '')
  if (!cleanPath || !cleanPrefix) return false
  return cleanPath === cleanPrefix || cleanPath.startsWith(`${cleanPrefix}/`)
}

/**
 * 「响应方式」选了超时 / 断连时，同屏提示本批有多少入口会中招。接口模式就是勾选数；
 * 前缀模式用已加载的接口清单（文档 + 录制）里落在该前缀下的数量给体感，清单还没加载时
 * 退回「1 条通配规则」。纯函数，方便随选择 / 输入实时联动并在单测里钉住口径。
 */
export function faultBatchNotice({
  responsePreset = 'normal',
  rangeType = 'prefix',
  selectedInterfaces = [],
  candidateItems = [],
  prefixResult = {}
} = {}) {
  if (responsePreset !== 'timeout' && responsePreset !== 'reset') return null
  const kind = responsePreset === 'timeout' ? '超时' : '断连'
  if (rangeType === 'interfaces') {
    const count = selectedInterfaces.length
    return {
      basis: 'interfaces',
      count,
      title: count
        ? `本批 ${count} 条都会中招（${kind}）`
        : `勾选接口后，本批生成的每条规则都会中招（${kind}）`,
      description: '只有命中这些规则的请求收不到响应体，其他规则、其他环境不受影响。'
    }
  }
  if (!prefixResult.ok) {
    return {
      basis: 'invalid',
      count: 0,
      title: `先修正路径前缀，才能算清本批会中招几条（${kind}）`,
      description: prefixResult.error || ''
    }
  }
  const seen = new Set()
  for (const item of candidateItems) {
    if (item && item.path && interfaceUnderPrefix(item.path, prefixResult.normalized)) {
      seen.add(interfaceKey(item.method || 'ANY', item.path))
    }
  }
  const matched = seen.size
  if (matched) {
    return {
      basis: 'matched',
      count: matched,
      title: `前缀 ${prefixResult.normalized} 下已识别 ${matched} 个接口，本批都会中招（${kind}）`,
      description: '之后新增到该前缀下的接口也会一并中招；仅命中本批规则的请求收不到响应体，其余路径与未命中请求不受影响。'
    }
  }
  return {
    basis: 'wildcard',
    count: 1,
    title: `本批 1 条通配规则，前缀 ${prefixResult.normalized} 下的所有请求都会中招（${kind}）`,
    description: '已加载的接口清单里没有该前缀下的接口；命中该通配规则的请求将收不到响应体，其他路径不受影响。'
  }
}

export function buildSummaryItems(state = {}, preview = null) {
  const rangeType = state.rangeType === 'interfaces' ? 'interfaces' : 'prefix'
  const wildcard = state.prefixResult?.wildcard || wildcardPathForPrefix(state.normalizedPrefix || '')
  const count = preview?.count ?? (rangeType === 'interfaces' ? (state.selectedInterfaces || []).length : 1)
  const defaultName = rangeType === 'prefix'
    ? `${state.normalizedPrefix || ''} 前缀 Mock`
    : `${(state.selectedInterfaces || []).length} 个接口各自命名`
  return [
    { key: 'environment', label: '环境', value: state.environmentLabel || '' },
    {
      key: 'range',
      label: '路径前缀',
      value: rangeType === 'prefix'
        ? `${wildcard}${state.prefixResult?.changed ? '（已规范化）' : ''}`
        : `选接口清单（${(state.selectedInterfaces || []).length} 个）`,
      badge: rangeType === 'prefix' ? '通配' : `${(state.selectedInterfaces || []).length} 条精确规则`
    },
    { key: 'method', label: '方法', value: normalizeMethodValue(state.method || 'ANY') },
    { key: 'conditions', label: '匹配条件', value: conditionsSummary(state.conditionRows || []) },
    { key: 'strategy', label: '响应策略', value: responseStrategyLabel(state.strategy || 'uniform') },
    { key: 'responseMode', label: '响应方式', value: responseModeSummary(state) },
    { key: 'expiry', label: '生效期', value: expiryLabel(state.expiryMode || 'permanent', state.customExpiresAt) },
    { key: 'name', label: '规则名称', value: cleanText(state.ruleName) || defaultName },
    {
      key: 'count',
      label: '预计生成条数',
      value: `${count} 条`,
      badge: state.enabled === false ? '草稿 · 停用' : '启用'
    }
  ]
}

export function extractConflicts(preview) {
  const conflicts = preview?.conflicts
  return Array.isArray(conflicts) ? conflicts : []
}

export function conflictDescription(conflict) {
  if (!conflict) return ''
  if (conflict.reason === 'batch-duplicate') {
    return `本批次第 ${conflict.candidateIndex + 1} 条与「${conflict.ruleName || '前一条'}」完全重复`
  }
  return `已存在相同规则 #${conflict.ruleId ?? ''} ${conflict.ruleName || ''}（${conflict.method || ''} ${conflict.path || ''}）`
}

export function buildSuccessCurl({ method = 'GET', url = '', envCode = 'dev', conditions = [] } = {}) {
  const httpMethod = String(method || 'GET').toUpperCase() === 'ANY' ? 'GET' : String(method || 'GET').toUpperCase()
  const headerLines = [`-H 'X-Mock-Env: ${envCode}'`]
  const queryParts = []
  let body = null
  for (const item of conditions) {
    const source = String(item.source || '').toUpperCase()
    if (source === 'HEADER' && item.field) {
      headerLines.push(`-H '${item.field}: ${item.value ?? ''}'`)
    } else if (source === 'QUERY' && item.field) {
      queryParts.push(`${encodeURIComponent(item.field)}=${encodeURIComponent(item.value ?? '')}`)
    } else if (source === 'BODY' && item.field) {
      const text = typeof item.value === 'string' ? item.value : JSON.stringify(item.value ?? null)
      body = item.field.startsWith('$') ? `{${JSON.stringify(item.field.replace(/^\$\.?/, ''))}:${JSON.stringify(item.value ?? null)}}` : text
      if (!headerLines.some((line) => line.toLowerCase().includes('content-type'))) {
        headerLines.push("-H 'Content-Type: application/json'")
      }
    }
  }
  let finalUrl = url
  if (queryParts.length) {
    finalUrl += `${url.includes('?') ? '&' : '?'}${queryParts.join('&')}`
  }
  const lines = [`curl -X ${httpMethod} '${finalUrl}' \\`]
  headerLines.forEach((line, index) => {
    const last = !body && index === headerLines.length - 1
    lines.push(`  ${line}${last ? '' : ' \\'}`)
  })
  if (body) {
    lines.push(`  -d '${body.replace(/'/g, "'\\''")}'`)
  }
  return lines.join('\n')
}

// ------------------------------------------------- 模板复用（backlog #5：从已有规则整套套用）
// 条件行的套用直接复用上方既有的 conditionRowsFromRule / parseMatchConditions。

/** 读接口把 faultInjection / responseSequence 序列化成 JSON 文本；对象取值时统一解析。 */
export function parseRuleObjectField(value) {
  if (value == null) return null
  if (typeof value !== 'string') return typeof value === 'object' ? value : null
  try {
    const parsed = JSON.parse(value)
    return parsed && typeof parsed === 'object' ? parsed : null
  } catch (error) {
    return null
  }
}

/** 反推统一响应表单：状态码 / 响应体 / 响应方式（slow 秒数与 timeout 挂起时长），并提示是否带响应序列。 */
export function responsePatchFromRule(rule, { defaultHoldMs = 15000 } = {}) {
  const fault = parseRuleObjectField(rule?.faultInjection)
  const delayMs = Number(rule?.delayMs) || 0
  let preset = 'normal'
  let seconds = null
  let holdMs = null
  if (fault?.mode === 'timeout') {
    preset = 'timeout'
    holdMs = Number(fault.holdMs) || defaultHoldMs
  } else if (fault?.mode === 'reset') {
    preset = 'reset'
  } else if (delayMs > 0) {
    preset = 'slow'
    seconds = Math.round((delayMs / 1000) * 10) / 10
  }
  return {
    statusCode: rule?.statusCode ?? null,
    body: typeof rule?.responseBody === 'string' ? rule.responseBody : '',
    preset,
    seconds,
    holdMs,
    hasSequence: Boolean(parseRuleObjectField(rule?.responseSequence)?.steps?.length)
  }
}
