/**
 * URL query helpers for the HTTP rule detail selection and list filters.
 *
 * `?id=<ruleId>` is the canonical shareable state. `editRuleId` stays supported for existing
 * cross-page links (logs / activity / active rules), but a manually selected rule drops it so a
 * stale edit target cannot override `id` on refresh.
 *
 * List filters use `q`, `status` and `httpMethod`. `method` / `path` are intentionally avoided
 * because they are transient create-prefill params produced by call-log links.
 */

const RULE_TRANSIENT_QUERY_KEYS = [
  'new',
  'import',
  'curl',
  'fromLogId',
  'templateId',
  'method',
  'path'
]

const HTTP_RULE_FILTER_QUERY_KEYS = ['q', 'status', 'httpMethod']
const HTTP_RULE_STATUS_FILTERS = ['all', 'enabled', 'disabled', 'template', 'expired']
const HTTP_RULE_METHOD_FILTERS = ['all', 'GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']

function textOf(value) {
  if (Array.isArray(value)) return textOf(value[0])
  if (typeof value === 'string') return value.trim()
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  return ''
}

/** Positive integer rule id, or null when absent / invalid. */
export function parseRuleId(value) {
  const text = textOf(value)
  if (!text || !/^\d+$/.test(text)) return null
  const id = Number(text)
  return Number.isSafeInteger(id) && id > 0 ? id : null
}

export function withRuleIdQuery(query = {}, ruleId, options = {}) {
  const next = { ...(query || {}) }
  const id = parseRuleId(ruleId)
  if (id) next.id = String(id)
  else delete next.id
  if (options.dropEditRuleId) delete next.editRuleId
  if (options.dropTransient) {
    for (const key of RULE_TRANSIENT_QUERY_KEYS) delete next[key]
  }
  return next
}

function normalize(query = {}) {
  const result = {}
  for (const key of Object.keys(query || {}).sort()) {
    const value = query[key]
    if (value === undefined || value === null) continue
    result[key] = Array.isArray(value) ? value.map((item) => String(item)) : String(value)
  }
  return result
}

export function sameRuleQuery(a = {}, b = {}) {
  return JSON.stringify(normalize(a)) === JSON.stringify(normalize(b))
}

/** Rule is visible in the environment encoded by the scoped URL. */
export function ruleBelongsToEnvironment(rule, environmentId) {
  if (!rule) return false
  if (!environmentId) return true
  return !rule.environmentId || rule.environmentId === environmentId
}

function normalizeStatusFilter(value) {
  const text = textOf(value).toLowerCase()
  return HTTP_RULE_STATUS_FILTERS.includes(text) ? text : 'all'
}

function normalizeMethodFilter(value) {
  const text = textOf(value).toUpperCase()
  return HTTP_RULE_METHOD_FILTERS.includes(text) ? text : 'all'
}

/** Canonical non-empty list-filter query entries. */
export function httpRuleFilterQuery(filters = {}) {
  const result = {}
  const keyword = textOf(filters.searchKeyword)
  if (keyword) result.q = keyword
  const status = normalizeStatusFilter(filters.statusFilter)
  if (status !== 'all') result.status = status
  const method = normalizeMethodFilter(filters.methodFilter)
  if (method !== 'all') result.httpMethod = method
  return result
}

export function readHttpRuleFilters(query = {}) {
  return {
    searchKeyword: textOf(query.q),
    statusFilter: normalizeStatusFilter(query.status),
    methodFilter: normalizeMethodFilter(query.httpMethod)
  }
}

/** Replace only filter keys, preserving selection (`id`) and unrelated query state. */
export function mergeHttpRuleFilterQuery(query = {}, filters = {}) {
  const next = { ...(query || {}) }
  for (const key of HTTP_RULE_FILTER_QUERY_KEYS) delete next[key]
  return { ...next, ...httpRuleFilterQuery(filters) }
}

export function sameHttpRuleFilterQuery(a = {}, b = {}) {
  return JSON.stringify(httpRuleFilterQuery(a)) === JSON.stringify(httpRuleFilterQuery(b))
}
