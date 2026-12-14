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
  return params
}
