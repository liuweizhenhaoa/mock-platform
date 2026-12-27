/**
 * Query builders for the invocation-log page.
 *
 * Kept outside the Vue component so the existing filter semantics (empty
 * values omitted, matched converted to a boolean, paging only for lists) can
 * be unit-tested without a browser or a component test runner.
 */
export function listLogParams(filters = {}) {
  return {
    ...filterParams(filters),
    page: filters.page ?? 0,
    size: filters.size ?? 20
  }
}

export function exportLogParams(filters = {}) {
  return filterParams(filters)
}

function filterParams(filters) {
  const params = {}
  if (filters.type) {
    params.type = filters.type
  }
  if (filters.matched !== '' && filters.matched !== undefined && filters.matched !== null) {
    params.matched = filters.matched === true || filters.matched === 'true'
  }
  if (filters.environment) {
    params.environment = filters.environment
  }
  if (filters.traceId) {
    params.traceId = filters.traceId
  }
  if (filters.tradeBatch) {
    params.tradeBatch = filters.tradeBatch
  }
  if (filters.headerName) {
    params.headerName = filters.headerName
  }
  if (filters.headerValue) {
    params.headerValue = filters.headerValue
  }
  if (filters.instanceId) {
    params.instanceId = filters.instanceId
  }
  if (filters.ruleId !== '' && filters.ruleId !== undefined && filters.ruleId !== null) {
    params.ruleId = filters.ruleId
  }
  if (filters.path) {
    params.path = filters.path
  }
  // 故障注入只看「是」：fault=true 过滤被超时/断连拦截的行，false 与未勾选一样不过滤。
  if (filters.fault === true || filters.fault === 'true') {
    params.fault = true
  }
  return params
}

export const LOG_FILTER_QUERY_KEYS = [
  'type',
  'matched',
  'traceId',
  'batch',
  'tradeBatch',
  'headerName',
  'headerValue',
  'instanceId',
  'path',
  'ruleId',
  'fault'
]

const LOG_TYPES = ['HTTP', 'METHOD', 'MQ', 'CACHE']

function textOf(value) {
  if (Array.isArray(value)) return textOf(value[0])
  if (typeof value === 'string') return value.trim()
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  return ''
}

/** Canonical route query for the invocation-log filters (empty values omitted). */
export function logFilterQuery(filters = {}) {
  const query = {}
  const type = textOf(filters.type)
  if (LOG_TYPES.includes(type)) query.type = type

  if (filters.matched === true || filters.matched === 'true') {
    query.matched = 'true'
  } else if (filters.matched === false || filters.matched === 'false') {
    query.matched = 'false'
  }

  const traceId = textOf(filters.traceId)
  if (traceId) query.traceId = traceId

  const tradeBatch = textOf(filters.tradeBatch) || textOf(filters.batch)
  if (tradeBatch) query.tradeBatch = tradeBatch

  for (const key of ['headerName', 'headerValue', 'instanceId', 'path']) {
    const value = textOf(filters[key])
    if (value) query[key] = value
  }

  const ruleId = textOf(filters.ruleId)
  if (ruleId) query.ruleId = ruleId

  if (filters.fault === true || filters.fault === 'true') {
    query.fault = 'true'
  }

  return query
}

/** Parse route query back into filter inputs; `batch` remains a supported alias of `tradeBatch`. */
export function readLogFilters(query = {}) {
  const type = textOf(query?.type)
  const matched = textOf(query?.matched)
  return {
    type: LOG_TYPES.includes(type) ? type : '',
    matched: matched === 'true' || matched === 'false' ? matched : '',
    traceId: textOf(query?.traceId),
    tradeBatch: textOf(query?.batch) || textOf(query?.tradeBatch),
    headerName: textOf(query?.headerName),
    headerValue: textOf(query?.headerValue),
    instanceId: textOf(query?.instanceId),
    path: textOf(query?.path),
    ruleId: textOf(query?.ruleId),
    fault: textOf(query?.fault) === 'true'
  }
}

/**
 * Replace only the filter keys in an existing query so selection (`id`), `returnTo` and other
 * page state survive filter edits and refresh/back navigation.
 */
export function mergeLogFilterQuery(baseQuery = {}, filters = {}) {
  const query = { ...(baseQuery || {}) }
  for (const key of LOG_FILTER_QUERY_KEYS) delete query[key]
  return Object.assign(query, logFilterQuery(filters))
}

/** True when the address bar already describes the same filter state. */
export function sameLogFilterQuery(query = {}, filters = {}) {
  const current = logFilterQuery(readLogFilters(query))
  return JSON.stringify(current) === JSON.stringify(logFilterQuery(filters))
}
