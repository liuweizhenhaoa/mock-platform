/**
 * URL query helpers for the activity (audit) stream filters.
 *
 * Filters live in the route query so refresh / shared links / browser back all restore the same
 * result set, while the selected event (`id`) and other page state are preserved.
 */

export const ACTIVITY_FILTER_QUERY_KEYS = [
  'environment',
  'actor',
  'action',
  'resourceType',
  'from',
  'to'
]

function textOf(value) {
  if (Array.isArray(value)) return textOf(value[0])
  if (typeof value === 'string') return value.trim()
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  return ''
}

function toDate(value) {
  if (!value) return null
  const date = value instanceof Date ? value : new Date(value)
  return Number.isNaN(date.getTime()) ? null : date
}

export function activityFilterQuery(filters = {}, dateRange = []) {
  const query = {}
  for (const key of ['environment', 'actor', 'action', 'resourceType']) {
    const value = textOf(filters[key])
    if (value) query[key] = value
  }
  const range = Array.isArray(dateRange) ? dateRange : []
  const from = toDate(range[0])
  const to = toDate(range[1])
  if (from) query.from = from.toISOString()
  if (to) query.to = to.toISOString()
  return query
}

export function readActivityFilters(query = {}) {
  const filters = {}
  for (const key of ['environment', 'actor', 'action', 'resourceType']) {
    filters[key] = textOf(query?.[key])
  }
  const from = toDate(textOf(query?.from))
  const to = toDate(textOf(query?.to))
  return {
    filters,
    dateRange: from && to ? [from, to] : []
  }
}

export function appliedActivityFilterQuery(query = {}) {
  const parsed = readActivityFilters(query)
  return activityFilterQuery(parsed.filters, parsed.dateRange)
}

export function hasPendingActivityFilters(query = {}, filters = {}, dateRange = []) {
  return JSON.stringify(activityFilterQuery(filters, dateRange))
    !== JSON.stringify(appliedActivityFilterQuery(query))
}

export function mergeActivityFilterQuery(baseQuery = {}, filters = {}, dateRange = []) {
  const query = { ...(baseQuery || {}) }
  for (const key of ACTIVITY_FILTER_QUERY_KEYS) delete query[key]
  return Object.assign(query, activityFilterQuery(filters, dateRange))
}

export function sameActivityFilterQuery(query = {}, filters = {}, dateRange = []) {
  const parsed = readActivityFilters(query)
  const current = activityFilterQuery(parsed.filters, parsed.dateRange)
  return JSON.stringify(current) === JSON.stringify(activityFilterQuery(filters, dateRange))
}

/** Parse an activity detail payload (JSON string or object) without throwing. */
export function parseActivityDetail(detail) {
  if (!detail) return {}
  if (typeof detail === 'object') return detail
  try {
    const parsed = JSON.parse(detail)
    return parsed && typeof parsed === 'object' ? parsed : {}
  } catch (error) {
    return {}
  }
}

/**
 * Build the rule page location for an activity event. HTTP/METHOD rules use editRuleId,
 * while MQ rules carry the selected rule `id` and (when present in detail) `topicId` so the
 * MQ page can pick the owning topic before restoring the rule selection from the URL.
 */
export function activityResourceLocation(row, { projectCode, envCode } = {}) {
  if (!row?.resourceId) return null
  const targetEnv = row.environmentCode || envCode
  if (!projectCode || !targetEnv) return null
  const section = {
    HTTP_RULE: 'http-rules',
    METHOD_RULE: 'method-rules',
    MQ_RULE: 'mq'
  }[row.resourceType]
  if (!section) return null
  const path = `/p/${projectCode}/e/${targetEnv}/${section}`
  if (row.resourceType === 'MQ_RULE') {
    const topicId = parseActivityDetail(row.detail).topicId
    const query = { id: String(row.resourceId) }
    if (topicId !== undefined && topicId !== null && String(topicId) !== '') {
      query.topicId = String(topicId)
    }
    return { path, query }
  }
  return { path, query: { editRuleId: String(row.resourceId) } }
}
