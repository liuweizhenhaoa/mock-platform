/**
 * URL query helpers for the HTTP rule detail selection.
 *
 * `?id=<ruleId>` is the canonical shareable state. `editRuleId` stays supported for existing
 * cross-page links (logs / activity / active rules), but a manually selected rule drops it so a
 * stale edit target cannot override `id` on refresh.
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
