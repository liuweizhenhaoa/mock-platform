/**
 * The endpoint (interface) view of HTTP rules: one `METHOD PATH` card, several Cases under it.
 *
 * Nothing here is a new platform concept. A Case *is* an ordinary rule; what the grouping adds is the
 * reading of it that the browser needs — which rule the SDK can switch to by name, which ones answer
 * from business fields instead, and which answer when nobody chooses anything. Keeping that in a pure
 * module means the workbench renders a decision that is unit-tested rather than one improvised in a
 * template, and the same rules the platform applies (marker header first, then priority) stay in one
 * place: `scripts/verify-frontend-cases.sh` proves the server agrees with it.
 */

import { isTemplateRule, matchOrderPreview, shadowPreview } from './rulePrecedence.js'

export const CASE_MARKER_HEADER = 'X-Mock-Case'
const CASE_NAME_PATTERN = /^[A-Za-z0-9][A-Za-z0-9._:-]*$/
const CASE_NAME_MAX_LENGTH = 64

/** Case names travel as an HTTP header value, so non-ASCII rule names cannot become one. */
export function suggestCaseName(value) {
  const slug = String(value == null ? '' : value).trim().replace(/[\s/]+/g, '-')
  if (!slug || slug.length > CASE_NAME_MAX_LENGTH) return ''
  return CASE_NAME_PATTERN.test(slug) ? slug : ''
}

/** Any header key/value pair, matching the platform's case-insensitive header lookup. */
function headerEntry(map, name) {
  if (!map || typeof map !== 'object') return null
  const wanted = String(name).toLowerCase()
  const found = Object.entries(map).find(([key]) => String(key).toLowerCase() === wanted)
  return found ? { header: found[0], value: found[1] } : null
}

/**
 * The platform stores `matchHeaders` / `matchQuery` / `matchConditions` as JSON text, so a rule read
 * back from the API carries strings, while a payload the console just built carries objects. Both
 * shapes reach this module, and treating a string as a map is what made a marker rule look like an
 * ordinary fallback, so every read goes through these two helpers.
 */
export function headerMapOf(value) {
  const parsed = typeof value === 'string' ? parseJson(value) : value
  if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return {}
  return parsed
}

export function conditionListOf(value) {
  const parsed = typeof value === 'string' ? parseJson(value) : value
  return Array.isArray(parsed) ? parsed : []
}

function parseJson(text) {
  try {
    return JSON.parse(text)
  } catch (error) {
    return null
  }
}

/**
 * The rule's own `X-Mock-Case` declaration, from either the legacy map or a structured condition.
 *
 * A read that names nothing — the legacy `*`, an empty value, or any operator other than equals — is
 * flagged `wildcard`, because no browser sends `X-Mock-Case: *` on purpose. When a rule carries both a
 * wildcard read and a named one, the named one wins: that is the order the platform's runtime echo and
 * the SDK's Case catalogue use, so the three views of one rule cannot disagree about what it is called.
 */
export function markerConditionOf(rule) {
  if (!rule) return null
  const readings = []
  const legacy = headerEntry(headerMapOf(rule.matchHeaders), CASE_MARKER_HEADER)
  if (legacy) {
    const value = String(legacy.value == null ? '' : legacy.value).trim()
    readings.push({ value, wildcard: !value || value === '*' })
  }
  const structured = conditionListOf(rule.matchConditions).find((condition) => condition
    && String(condition.source || 'HEADER').toUpperCase() === 'HEADER'
    && String(condition.field || '').toLowerCase() === CASE_MARKER_HEADER.toLowerCase())
  if (structured) {
    const operator = String(structured.operator || 'equals').toLowerCase()
    const raw = structured.value && typeof structured.value === 'object'
      ? String(structured.value.text ? structured.value.text : structured.value.value ?? '')
      : String(structured.value ?? '')
    const value = raw.trim()
    readings.push({ value, wildcard: operator !== 'equals' || !value || value === '*' })
  }
  return readings.find((reading) => !reading.wildcard) || readings[0] || null
}

/**
 * The words for one condition, shared with the SDK's debug panel.
 *
 * `mock-frontend-sdk/src/marker-labels.js` owns this vocabulary: the same `X-Mock-Case` read has to sound
 * the same in the floating panel and in the console, and `equals` versus `contains` is exactly the
 * difference between "my switch worked" and "a longer marker still landed on that Case". The console keeps
 * its own copy instead of importing across packages because that would widen its dev-server file
 * allowance; `endpointCases.test.js` compares the two tables key for key and renders a whole operator
 * matrix through both, so a label changed on one side fails the console suite. The Case rows also render
 * the legacy body types through this table: `json` keeps fields the rule never mentioned, so it gets its
 * own words rather than borrowing 完全相等.
 */
export const MARKER_OPERATOR_LABEL = {
  contains: '包含',
  equals: '完全相等',
  exact: '完全相等',
  json: '包含这些字段',
  notequals: '不等于',
  regex: '正则匹配',
  exists: '只要头存在',
  notexists: '不带该头',
  in: '属于列表'
}

/**
 * `任意值`, `包含 del`, `完全相等 declined`, `只要头存在` — the condition as the matcher really applies it,
 * so a row never shows a bare English operator literal.
 */
export function markerConditionText(condition) {
  const value = String((condition && condition.value) || '')
  // "*" is how a legacy existence read is stored: any value at all reaches that rule.
  if (value === '*') return '任意值'
  const operator = String(condition && condition.operator).toLowerCase()
  const label = MARKER_OPERATOR_LABEL[operator] || MARKER_OPERATOR_LABEL.equals
  // An existence read never compares a value, so printing one would claim it does.
  if (operator === 'exists' || operator === 'notexists') return label
  return value ? `${label} ${value}` : label
}

/** What makes a business Case answer, excluding the marker itself (it *is* the Case). */
export function businessConditions(rule) {
  const out = []
  Object.entries(headerMapOf(rule?.matchQuery)).forEach(([field, value]) => {
    out.push({ kind: 'query', field, operator: 'equals', value: String(value ?? '') })
  })
  ;(conditionListOf(rule?.matchConditions)).forEach((condition) => {
    if (!condition) return
    const source = String(condition.source || 'HEADER').toUpperCase()
    const field = String(condition.field || '')
    if (source === 'HEADER' && field.toLowerCase() === CASE_MARKER_HEADER.toLowerCase()) return
    const value = condition.value && typeof condition.value === 'object'
      ? String(condition.value.text ?? condition.value.value ?? '')
      : String(condition.value ?? '')
    out.push({
      kind: source === 'QUERY' ? 'query' : source === 'BODY' ? 'body' : 'header',
      // 写入侧会把 Body 字段归一化成 `$.a.b` 的 JSONPath 形态；读侧统一剥回点分路径，
      // 整串匹配的 `$` 保持不变（调用方用它区分 legacy bodyMatchType）。
      field: source === 'BODY' && field.startsWith('$.') ? field.slice(2) : field,
      operator: String(condition.operator || 'equals'),
      value
    })
  })
  const bodyType = String(rule?.bodyMatchType || 'NONE').toUpperCase()
  if (bodyType !== 'NONE') {
    out.push({ kind: 'body', field: '$', operator: bodyType.toLowerCase(), value: String(rule?.bodyMatchValue ?? '') })
  }
  if (String(rule?.sourceIps || '').trim()) {
    out.push({ kind: 'ip', field: 'sourceIp', operator: 'in', value: String(rule.sourceIps).trim() })
  }
  return out
}

/**
 * `switch` can be picked by a person in the browser, `business` is answered by the caller's real
 * request, `fallback` is the unconditional answer, and `any` reads the marker for every Case name
 * (so it cannot be named either).
 */
export function caseKindOf(rule) {
  const marker = markerConditionOf(rule)
  if (marker) return marker.wildcard ? 'any' : 'switch'
  return businessConditions(rule).length ? 'business' : 'fallback'
}

export function isSwitchableCase(rule) {
  const kind = caseKindOf(rule)
  if (kind !== 'switch') return false
  return Boolean(suggestCaseName(markerConditionOf(rule).value))
}

/** The name a Case is advertised by: its marker value when it has one, otherwise a safe rule name. */
export function caseNameOf(rule) {
  const marker = markerConditionOf(rule)
  if (marker && !marker.wildcard) return suggestCaseName(marker.value)
  if (businessConditions(rule).length) return ''
  return suggestCaseName(rule?.name)
}

export function sequenceInfoOf(rule) {
  const sequence = rule?.responseSequence
  if (!sequence || typeof sequence !== 'object') return null
  const steps = Array.isArray(sequence.steps) ? sequence.steps.length : 0
  if (!steps) return null
  return { steps, mode: String(sequence.mode || 'last') }
}

/** `*` / `**` / `{id}` in the path means the card covers more than one concrete URL. */
export function isWildcardPath(path) {
  return /[*{]/.test(String(path || ''))
}

/** Rules expire; an expired one must not be advertised as an available Case. */
function isLive(rule, now) {
  if (!rule || !rule.enabled) return false
  const expires = rule.expiresAt ? new Date(rule.expiresAt).getTime() : NaN
  return Number.isNaN(expires) || expires > now
}

function endpointKey(rule) {
  return `${String(rule.method || 'GET').toUpperCase()} ${String(rule.path || '').trim()}`
}

/**
 * Group rules into interface cards, ordered the way the platform would answer them (priority desc,
 * id asc). Template rules and other environments stay out; a rule whose environment is unknown
 * (`environmentId == null`) belongs to every environment in the legacy data, so it is kept when the
 * caller passes no scope.
 */
export function groupByEndpoint(rules, options = {}) {
  const now = options.now ?? Date.now()
  const environmentId = options.environmentId ?? null
  const endpoints = new Map()
  for (const rule of rules || []) {
    if (!rule || !rule.path) continue
    if (isTemplateRule(rule, now)) continue
    if (environmentId != null && rule.environmentId != null && rule.environmentId !== environmentId) continue
    const key = endpointKey(rule)
    if (!endpoints.has(key)) endpoints.set(key, { key, method: key.split(' ')[0], path: key.slice(key.indexOf(' ') + 1), rules: [] })
    endpoints.get(key).rules.push(rule)
  }
  const ordered = [...endpoints.values()].map((endpoint) => {
    const rulesInOrder = endpoint.rules.slice().sort((a, b) => Number(b.priority || 0) - Number(a.priority || 0)
      || Number(a.id || 0) - Number(b.id || 0))
    const cases = rulesInOrder.map((rule) => describeCase(rule, now))
    const lastTouched = rulesInOrder
      .map((rule) => Date.parse(rule.updatedAt || rule.createdAt || '') || 0)
      .reduce((max, value) => (value > max ? value : max), 0)
    return {
      ...endpoint,
      rules: rulesInOrder,
      cases,
      wildcard: isWildcardPath(endpoint.path),
      liveCount: cases.filter((entry) => entry.live).length,
      switchableCount: cases.filter((entry) => entry.switchable).length,
      hasFallback: cases.some((entry) => entry.kind === 'fallback' && entry.live),
      lastTouched: lastTouched || null,
      lastEditor: (rulesInOrder.find((rule) => rule.updatedBy || rule.createdBy) || {}).updatedBy
        || (rulesInOrder.find((rule) => rule.updatedBy || rule.createdBy) || {}).createdBy || '',
      issues: endpointIssues({ rules: rulesInOrder, cases }, now)
    }
  })
  return ordered.sort((a, b) => (b.lastTouched || 0) - (a.lastTouched || 0)
    || a.key.localeCompare(b.key))
}

/** One row of the Case list: name, whether a person can click it, and why. */
export function describeCase(rule, now = Date.now()) {
  const kind = caseKindOf(rule)
  return {
    id: rule.id,
    rule,
    kind,
    name: caseNameOf(rule),
    switchable: kind === 'switch' && Boolean(suggestCaseName(markerConditionOf(rule)?.value)),
    live: isLive(rule, now),
    enabled: Boolean(rule.enabled),
    expired: Boolean(rule.expiresAt && new Date(rule.expiresAt).getTime() <= now),
    priority: Number(rule.priority || 0),
    statusCode: Number(rule.statusCode || 200),
    delayMs: Number(rule.delayMs || 0),
    /** 超时 / 断连配置原样带出（null 即正常）；措辞由调用方的 describeFault 负责，避免这里再造一份。 */
    fault: rule.faultInjection || null,
    conditions: businessConditions(rule),
    sequence: sequenceInfoOf(rule),
    updatedBy: rule.updatedBy || rule.createdBy || '',
    updatedAt: rule.updatedAt || rule.createdAt || ''
  }
}

/**
 * The state cases of a card. Each one is phrased as what a person is about to experience, because a
 * warning that says "配置不完整" gets ignored while "没选 Case 时会 404" gets read.
 */
export function endpointIssues(endpoint, now = Date.now()) {
  const cases = endpoint.cases || []
  const issues = []
  if (!cases.length) {
    issues.push({ level: 'info', text: '这个接口还没有可用规则' })
    return issues
  }
  if (!cases.some((entry) => entry.kind === 'fallback' || entry.kind === 'any')) {
    issues.push({
      level: 'warning',
      text: '没有默认兜底：Case 条件都不满足时平台回 404 NO_RULE，请求会打到真实后端'
    })
  }
  if (!cases.some((entry) => entry.switchable)) {
    issues.push({ level: 'info', text: '只有默认兜底：前端没有可手动切换的 Case' })
  }
  const names = cases.filter((entry) => entry.switchable).map((entry) => entry.name.toLowerCase())
  const duplicated = names.filter((name, index) => name && names.indexOf(name) !== index)
  if (duplicated.length) {
    issues.push({
      level: 'warning',
      text: `Case 名重复（${[...new Set(duplicated)].join('、')}）：同名的两条规则只会按 priority 选一条`
    })
  }
  const unconditioned = cases.filter((entry) => entry.kind === 'fallback' && entry.priority > 0)
  if (unconditioned.length) {
    issues.push({
      level: 'warning',
      text: '无条件规则 priority>0 会盖住兜底：它其实是当前的默认响应，条件 Case 可能永远不会命中'
    })
  }
  const expired = cases.filter((entry) => entry.expired)
  if (expired.length) {
    issues.push({ level: 'info', text: `${expired.length} 条规则已过期，不再参与命中` })
  }
  const stopped = cases.filter((entry) => !entry.enabled && !entry.expired)
  if (stopped.length && !cases.some((entry) => entry.kind === 'fallback' && entry.enabled)) {
    issues.push({ level: 'warning', text: '兜底规则已停用：没命中时不会透传真实后端以外的兜底' })
  }
  return issues
}

/**
 * 「改这个 Case 会影响谁」. `shades` are the rules this one outranks on the same interface (they still
 * answer requests whose conditions only they satisfy), `nextIfDisabled` is what takes over when it is
 * switched off, and `usage` is optional: pass the rows of {@link indexHitStats} keyed by rule id, and
 * without them the UI says so instead of inventing a number.
 */
export function caseImpact(caseEntry, rules, options = {}) {
  const rule = caseEntry?.rule
  if (!rule) return { shades: [], order: [], nextIfDisabled: null, usage: null }
  // `shadowPreview` keeps the caller's array order; the sidebar has to read as hit order instead.
  const shades = shadowPreview(rule, rules, options)
    .sort((a, b) => Number(b.priority || 0) - Number(a.priority || 0) || Number(a.id || 0) - Number(b.id || 0))
  const order = matchOrderPreview(rule, rules, options)
  const behind = order.filter((entry) => !entry.isCandidate
    && Number(entry.priority || 0) <= Number(rule.priority || 0))
  return {
    shades,
    order,
    nextIfDisabled: behind[0] || null,
    usage: (options.usage || {})[String(rule.id)] ?? null
  }
}

/** Add (or rename) the hand-switch marker on a rule payload. The platform side needs nothing else. */
export function withCaseMarker(payload, caseName) {
  const name = suggestCaseName(caseName)
  if (!name) return withoutCaseMarker(payload)
  const next = { ...payload }
  const matchHeaders = { ...headerMapOf(next.matchHeaders) }
  // Drop any differently-cased twin first: two `x-mock-case` keys would confuse the reader, not the matcher.
  for (const key of Object.keys(matchHeaders)) {
    if (key.toLowerCase() === CASE_MARKER_HEADER.toLowerCase() && key !== CASE_MARKER_HEADER) delete matchHeaders[key]
  }
  matchHeaders[CASE_MARKER_HEADER] = name
  next.matchHeaders = matchHeaders
  // The structured form must not keep a stale marker condition.
  if (next.matchConditions != null) {
    next.matchConditions = conditionListOf(next.matchConditions).filter((condition) => !(condition
      && String(condition.source || 'HEADER').toUpperCase() === 'HEADER'
      && String(condition.field || '').toLowerCase() === CASE_MARKER_HEADER.toLowerCase()))
  }
  return next
}

export function withoutCaseMarker(payload) {
  const next = { ...payload }
  if (next.matchHeaders) {
    const matchHeaders = { ...headerMapOf(next.matchHeaders) }
    for (const key of Object.keys(matchHeaders)) {
      if (key.toLowerCase() === CASE_MARKER_HEADER.toLowerCase()) delete matchHeaders[key]
    }
    next.matchHeaders = matchHeaders
  }
  if (next.matchConditions != null) {
    next.matchConditions = conditionListOf(next.matchConditions).filter((condition) => !(condition
      && String(condition.source || 'HEADER').toUpperCase() === 'HEADER'
      && String(condition.field || '').toLowerCase() === CASE_MARKER_HEADER.toLowerCase()))
  }
  return next
}

/**
 * A Case that is meant to be picked by hand must outrank the fallback, or the platform answers the
 * fallback and the click looks broken. Convention: fallback 0, Case rules 10.
 */
export function recommendedPriority(caseName, fallbackPriority = 0) {
  return caseName ? Math.max(Number(fallbackPriority || 0) + 10, 10) : Number(fallbackPriority || 0)
}

/** Payload for "clone this Case": same conditions, a name that cannot collide, priority kept. */
export function caseDraftFromRule(rule) {
  return {
    name: `${String(rule?.name || 'case')}-copy`,
    path: rule?.path || '',
    method: String(rule?.method || 'GET').toUpperCase(),
    statusCode: Number(rule?.statusCode || 200),
    contentType: rule?.contentType || 'application/json',
    responseBody: rule?.responseBody ?? '{}',
    delayMs: Number(rule?.delayMs || 0),
    priority: Number(rule?.priority || 0),
    enabled: rule?.enabled !== false,
    environmentId: rule?.environmentId ?? null,
    matchHeaders: { ...headerMapOf(rule?.matchHeaders) },
    matchQuery: { ...headerMapOf(rule?.matchQuery) },
    matchConditions: conditionListOf(rule?.matchConditions).map((condition) => ({ ...condition })),
    bodyMatchType: rule?.bodyMatchType || 'NONE',
    bodyMatchValue: rule?.bodyMatchValue ?? null,
    sourceIps: rule?.sourceIps || '',
    responseSequence: rule?.responseSequence || null,
    permanent: rule?.permanent !== false,
    expiresAt: rule?.expiresAt || null
  }
}

/** Quick filter over the cards: method+path, rule name, or Case name. */
export function filterEndpoints(endpoints, keyword) {
  const needle = String(keyword || '').trim().toLowerCase()
  if (!needle) return endpoints
  return endpoints.filter((endpoint) => endpoint.key.toLowerCase().includes(needle)
    || endpoint.cases.some((entry) => (entry.name || '').toLowerCase().includes(needle)
      || String(entry.rule?.name || '').toLowerCase().includes(needle)))
}

const HIT_TOTALS = {
  hits: 0,
  misses: 0,
  faults: 0,
  rulesWithHits: 0,
  pathsWithMisses: 0,
  orphanRules: 0,
  orphanHits: 0
}

/**
 * Fold `GET /projects/:id/http-rules/hit-stats` into the lookups the workbench renders.
 *
 * The folding lives here, not in the template, because the cards, the Case rows and the sidebar have to
 * read the *same* numbers: a card that said 3 次 while its two Cases said 1 + 2 would destroy the one
 * thing the panel exists for. The backend omits null fields, so every read uses `|| null` rather than
 * assuming a key is present.
 */
export function indexHitStats(stats) {
  const payload = stats && typeof stats === 'object' ? stats : null
  const byRule = {}
  ;(payload?.rules || []).forEach((row) => {
    if (row && row.ruleId != null) byRule[String(row.ruleId)] = row
  })
  const byEndpoint = {}
  ;(payload?.endpoints || []).forEach((row) => {
    if (row && row.key) byEndpoint[row.key] = row
  })
  const misses = (payload?.paths || []).filter((row) => row && row.path).map((row) => ({
    ...row,
    method: String(row.method || '').toUpperCase(),
    key: `${String(row.method || '').toUpperCase()} ${row.path}`
  }))
  return {
    loaded: Boolean(payload),
    windowHours: Number(payload?.windowHours) > 0 ? Number(payload.windowHours) : 24,
    generatedAt: payload?.generatedAt || null,
    totals: { ...HIT_TOTALS, ...(payload?.totals || {}) },
    truncated: payload?.pathGroupsTruncated === true,
    byRule,
    byEndpoint,
    misses
  }
}

/** One Case's evidence in the window, or null when nothing answered with it. Never a fabricated 0. */
export function ruleUsage(index, ruleId) {
  if (!index?.loaded || ruleId == null) return null
  return index.byRule[String(ruleId)] || null
}

/**
 * `*` / `**` / `{id}` in a rule path covers many concrete URLs, and the miss rows only carry the URL a
 * request actually arrived on. So a wildcard card has to fold those rows itself; matching is anchored
 * per segment (`*` never crosses `/`) the way the platform's own matcher does.
 */
export function pathMatchesPattern(pattern, requestPath) {
  const source = String(pattern || '').trim()
  const target = String(requestPath || '').trim()
  if (!source || !target) return false
  if (!isWildcardPath(source)) return source === target
  let regex = ''
  for (let index = 0; index < source.length;) {
    if (source.startsWith('**', index)) {
      regex += '.*'
      index += 2
    } else if (source[index] === '*') {
      regex += '[^/]*'
      index += 1
    } else if (source[index] === '{') {
      const end = source.indexOf('}', index)
      if (end > index) {
        regex += '[^/]+'
        index = end + 1
      } else {
        regex += '\\{'
        index += 1
      }
    } else {
      regex += source[index].replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
      index += 1
    }
  }
  try {
    return new RegExp(`^${regex}$`).test(target)
  } catch (error) {
    return false
  }
}

/**
 * Whether the rule that produced an interface's newest hit is that interface's default answer. The
 * aggregation gives back a `lastRuleId` and nothing else about the rule, and a marker nobody claimed can
 * land on a business rule as easily as on the fallback — so the sentence about who answered has to look
 * the rule up in the card it belongs to instead of assuming the cheapest explanation.
 */
function answeredByFallback(endpoint, hits) {
  const ruleId = String(hits?.lastRuleId ?? '')
  if (!ruleId || ruleId === 'null') return false
  const rule = (endpoint?.rules || []).find((entry) => String(entry?.id ?? '') === ruleId)
  return rule ? caseKindOf(rule) === 'fallback' : false
}

/**
 * What one interface card shows for the window: combined hits of its Cases, the newest hit, and the
 * misses that landed on this URL. `reasons` stays a `{ REASON: count }` map because the UI lists them
 * rather than reducing them to one number — `NO_RULE` and `MISSING_ENV` need different fixes.
 */
export function endpointUsage(index, endpoint) {
  if (!index || !endpoint) return null
  const hits = index.byEndpoint[endpoint.key] || null
  const missRows = endpoint.wildcard
    ? index.misses.filter((row) => row.method === endpoint.method
      && pathMatchesPattern(endpoint.path, row.path))
    : index.misses.filter((row) => row.key === endpoint.key)
  const misses = missRows.reduce((sum, row) => sum + Number(row.misses || 0), 0)
  const reasons = {}
  missRows.forEach((row) => Object.entries(row.reasons || {}).forEach(([reason, count]) => {
    reasons[reason] = (reasons[reason] || 0) + Number(count || 0)
  }))
  const newest = missRows.reduce((best, row) => (row.lastLogId
    && (!best || Number(row.lastLogId) > Number(best.lastLogId)) ? row : best), null)
  return {
    key: endpoint.key,
    windowHours: index.windowHours,
    hits: Number(hits?.hits || 0),
    // 命中里被故障注入（超时/断连）拦截的部分；后端和卡片同源，这里只做缺省兜底。
    faults: Number(hits?.faults || 0),
    lastHitAt: hits?.lastHitAt || null,
    lastRuleId: hits?.lastRuleId ?? null,
    // The card's newest hit may itself be a marker nobody owns, which is a per-interface fact too.
    claim: caseClaimOf(hits, { fallback: answeredByFallback(endpoint, hits) }),
    missRows,
    misses,
    reasons,
    lastMissAt: newest?.lastMissAt || null,
    hasTraffic: Number(hits?.hits || 0) > 0 || misses > 0
  }
}

/**
 * Why there are no numbers on screen, as distinct phases: 「还没查」「正在查」「没查到」 and
 * 「近 24h 确实没有流量」 tell a person different things about whether a Case is alive, so they must not
 * collapse into one placeholder.
 */
export function hitStatsPhase({ loading = false, error = null, index = null } = {}) {
  if (loading) return 'loading'
  if (error) return 'error'
  if (!index?.loaded) return 'idle'
  if (!Number(index.totals.hits) && !Number(index.totals.misses)) return 'empty'
  return 'ready'
}

/** The one-line evidence text: what the last request looked like, without pretending to be the body. */
export function evidenceSummary(row) {
  const usage = row && typeof row === 'object' ? row : null
  if (!usage) return ''
  const parts = []
  if (usage.lastRequestPath) {
    const query = usage.lastRequestQuery ? `?${usage.lastRequestQuery}` : ''
    parts.push(`${usage.lastRequestMethod || ''} ${usage.lastRequestPath}${query}`.trim())
  }
  if (usage.lastCaseHeader) parts.push(`${CASE_MARKER_HEADER}: ${usage.lastCaseHeader}`)
  if (usage.lastStatus) parts.push(String(usage.lastStatus))
  if (usage.lastDurationMs != null) parts.push(`${usage.lastDurationMs}ms`)
  return parts.join(' · ')
}

/**
 * Whether an evidence row's request got the Case it asked for.
 *
 * `lastCaseHeader` only proves somebody *sent* the marker; `lastCaseClaimed` is the platform's answer to
 * whether the rule that replied is the rule that marker names. Reading the pair here, instead of
 * squaring names in a template, is what lets a fallback row say 「这个头没被认领」 about a typo Case
 * rather than showing a 200 and letting the reader conclude the switch worked.
 *
 * States: `none` nobody asked · `claimed` the named Case answered · `fallback` the marker matched no
 * Case rule so the interface's default answer replied (only said when the caller can prove that rule is
 * the default) · `other` a rule that owns no Case answered, named when the evidence carries its name ·
 * `unanswered` the request got no rule at all (no verdict, because nothing answered it).
 *
 * A claimed Case is not always spelled the same way twice: a legacy header rule accepts any marker that
 * contains its value, so `X-Mock-Case: my-declined-2` is Case 「declined」 answering. The backend already
 * judged that against the rule's own marker test, so the only work left here is to say which spelling did.
 */
export function caseClaimOf(row, { fallback = false } = {}) {
  const usage = row && typeof row === 'object' ? row : null
  const asked = usage?.lastCaseHeader
  if (!usage || !asked) return { state: 'none', text: '', warning: false }
  const answered = usage.lastCaseName || null
  if (usage.lastCaseClaimed === true) {
    // The backend claimed it against the answering rule's own marker test, so a name that only contains the
    // Case's is the same Case answering — legacy header rules match a substring, not the whole value.
    const sameName = !answered || asked.trim().toLowerCase() === answered.trim().toLowerCase()
    return sameName
      ? { state: 'claimed', text: `${CASE_MARKER_HEADER}: ${asked} 已生效`, warning: false }
      : {
          state: 'claimed',
          text: `${CASE_MARKER_HEADER}: ${asked} 已生效（由 Case「${answered}」按包含命中）`,
          warning: false
        }
  }
  if (usage.lastCaseClaimed == null) {
    return {
      state: 'unanswered',
      text: `携带 ${CASE_MARKER_HEADER}: ${asked}，但没有规则回答这次请求`,
      warning: true
    }
  }
  if (answered) {
    return {
      state: 'other',
      text: `携带 ${CASE_MARKER_HEADER}: ${asked}，实际由 Case「${answered}」回答`,
      warning: true
    }
  }
  if (fallback) {
    return {
      state: 'fallback',
      text: `携带 ${CASE_MARKER_HEADER}: ${asked}，未匹配任何 Case 规则，由兜底规则回答`,
      warning: true
    }
  }
  // An unclaimed marker does not imply the interface's default answer took it: a rule matched on business
  // fields, or one that reads the marker without naming a Case, lands here too. Blaming the fallback would
  // send the person to edit the wrong rule, so name whatever the platform says answered.
  const by = String(usage.lastRuleName || '').trim()
  return {
    state: 'other',
    text: by
      ? `携带 ${CASE_MARKER_HEADER}: ${asked}，未匹配任何 Case 规则，由规则「${by}」回答`
      : `携带 ${CASE_MARKER_HEADER}: ${asked}，未匹配任何 Case 规则，由一条不认领 Case 的规则回答`,
    warning: true
  }
}

/**
 * The hits the headline deliberately leaves out. Counting a deleted rule's old traffic into
 * `totals.hits` would make the bar disagree with the cards under it, so the aggregation keeps the bar
 * reconcilable and this says where the rest went.
 */
export function orphanTrafficNote(totals) {
  const hits = Number(totals?.orphanHits || 0)
  if (!hits) return ''
  const rules = Number(totals?.orphanRules || 0)
  return `另有 ${hits} 次命中来自${rules ? ` ${rules} 条已删除规则` : '已删除规则'}，未计入合计`
}

/**
 * The Case whose detail/impact panel is open. The workbench opens with nothing picked and keeps the
 * middle column full width until a Case row is clicked, so an empty or stale selection stays closed
 * instead of silently falling back to the first Case.
 */
export function pickedCaseOf(cases, selectedId) {
  if (selectedId == null || selectedId === '') return null
  return (Array.isArray(cases) ? cases : []).find((entry) => entry?.id === selectedId) || null
}

/** Clicking the open Case again closes it; clicking another Case opens that one. */
export function nextCaseSelection(currentId, clickedId) {
  if (clickedId == null || clickedId === '') return null
  return currentId === clickedId ? null : clickedId
}

// ---------------------------------------------------------------- 示例请求与命中自检（backlog #3）

/** Query/Body 的值在 JSON 里多半是数字或布尔，示例要跟配置同型，否则后端按 JSON 类型比较会差型。 */
function typedSampleValue(value) {
  const text = String(value ?? '')
  if (text === 'true') return true
  if (text === 'false') return false
  if (text !== '' && /^-?\d+(\.\d+)?$/.test(text)) return Number(text)
  return text
}

function setDeep(target, dottedField, value) {
  const parts = String(dottedField).split('.').filter(Boolean)
  if (!parts.length) return
  let node = target
  for (const part of parts.slice(0, -1)) {
    if (node[part] == null || typeof node[part] !== 'object') node[part] = {}
    node = node[part]
  }
  node[parts.at(-1)] = value
}

/**
 * 把一个 Case 的业务条件翻译成一个「照这样调应该会命中它」的示例请求（backlog #3）。
 * 只处理能明确表达的读法：equals/contains 直接给值，exists 给占位值，其它算子（regex、
 * notEquals、notExists）与来源 IP 不做臆测，放进 notes 让界面如实说明。`baseUrl` 传
 * 具体化的 /mock/{project}{path}，这里只负责拼 query、组 body、出 curl。
 */
export function exampleRequestForCase(rule, { baseUrl = '', envCode = '', method, path, marker = '' } = {}) {
  const rawMethod = String(method || rule?.method || 'GET').toUpperCase()
  const effectiveMethod = rawMethod === 'ANY' ? 'GET' : rawMethod
  const headers = { 'X-Mock-Env': envCode || '<env>' }
  // 可手切的 Case 走标记头；调用方不带它就命中不了这条，示例必须替它带上。
  if (marker) headers[CASE_MARKER_HEADER] = String(marker)
  const query = {}
  const bodyFields = {}
  const notes = []
  let rawBody = null
  // legacy matchHeaders 不在 businessConditions 里（那里只收 marker 之外的结构化条件），
  // 但示例请求要能带上这些真实条件；标记头本身不属于业务字段，跳过。
  Object.entries(headerMapOf(rule?.matchHeaders)).forEach(([field, value]) => {
    if (field.toLowerCase() === CASE_MARKER_HEADER.toLowerCase()) return
    if (value === '*') {
      headers[field] = '1'
      notes.push(`Header ${field} 只要求存在，示例值用 1`)
    } else {
      headers[field] = String(value ?? '')
    }
  })
  for (const row of businessConditions(rule)) {
    if (row.kind === 'query') {
      if (row.operator === 'equals' || row.operator === 'contains') query[row.field] = String(row.value ?? '')
      else if (row.operator === 'exists') {
        query[row.field] = '1'
        notes.push(`Query ${row.field} 只要求存在，示例值用 1`)
      } else notes.push(`Query ${row.field} 的「${row.operator}」读法无法用固定示例表达`)
    } else if (row.kind === 'header') {
      if (row.operator === 'equals') headers[row.field] = String(row.value ?? '')
      else if (row.operator === 'exists') {
        headers[row.field] = '1'
        notes.push(`Header ${row.field} 只要求存在，示例值用 1`)
      } else notes.push(`Header ${row.field} 的「${row.operator}」读法无法用固定示例表达`)
    } else if (row.kind === 'body') {
      if (row.field === '$') {
        if (row.operator === 'equals' || row.operator === 'json' || row.operator === 'exact') rawBody = String(row.value ?? '')
        else if (row.operator === 'contains') {
          rawBody = String(row.value ?? '')
          notes.push('Body 是「包含」读法，示例把整段文本当作请求体')
        } else notes.push(`Body 整体的「${row.operator}」读法无法用固定示例表达`)
      } else if (row.operator === 'equals' || row.operator === 'contains') {
        setDeep(bodyFields, row.field, row.operator === 'equals' ? typedSampleValue(row.value) : String(row.value ?? ''))
        if (row.operator === 'contains') notes.push(`Body ${row.field} 是「包含」读法，示例直接给整值`)
      } else if (row.operator === 'exists') {
        setDeep(bodyFields, row.field, 1)
        notes.push(`Body ${row.field} 只要求存在，示例值用 1`)
      } else notes.push(`Body ${row.field} 的「${row.operator}」读法无法用固定示例表达`)
    } else if (row.kind === 'ip') {
      notes.push('来源 IP 条件需要在匹配的机器上发起请求')
    }
  }
  const allowsBody = !['GET', 'HEAD'].includes(effectiveMethod)
  const hasFields = Object.keys(bodyFields).length > 0
  const body = allowsBody ? (rawBody ?? (hasFields ? JSON.stringify(bodyFields, null, 2) : null)) : null
  if (!allowsBody && (rawBody != null || hasFields)) notes.push('GET/HEAD 不携带请求体，Body 条件请用 curl 手工验证')
  const search = new URLSearchParams()
  Object.entries(query).forEach(([key, value]) => search.append(key, value))
  const url = search.toString() ? `${baseUrl}?${search.toString()}` : baseUrl
  const curlHeaders = Object.entries(headers).map(([key, value]) => `-H '${key}: ${value}'`)
  if (body != null) curlHeaders.push(`-H 'Content-Type: application/json' -d '${body.replace(/\n/g, '').replace(/'/g, "'\\''")}'`)
  const curl = `curl -i -X ${effectiveMethod} '${url || '<平台地址>/mock/…'}' ${curlHeaders.join(' ')}`.trim()
  // fetch 用的可执行形态：占位 env 不发起真实请求。
  const runnable = Boolean(baseUrl) && Boolean(envCode) && envCode !== '<env>'
  return {
    method: effectiveMethod,
    url,
    query,
    headers,
    body,
    notes,
    curl,
    runnable,
    fetchHeaders: { ...headers, ...(body != null ? { 'Content-Type': 'application/json' } : {}) },
    fetchBody: body
  }
}

/** 编辑弹窗用的 Body 字段行（不含 legacy 整串匹配的 `$`）。 */
export function bodyRowsFromRule(rule) {
  return businessConditions(rule)
    .filter((row) => row.kind === 'body' && row.field !== '$')
    .map((row) => ({ name: row.field, operator: row.operator, value: row.value }))
}

/** Case 是否带故障注入：带故障的自检会被挂起/断连拦住，界面对此改用提示而不是发请求。 */
export function hasFaultInjection(rule) {
  const fault = rule?.faultInjection
  if (!fault) return false
  if (typeof fault === 'string') return fault.includes('"mode"') || fault.includes("'mode'")
  return Boolean(fault.mode)
}
