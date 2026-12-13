/**
 * Keeps the shareable /p/:projectCode/e/:envCode/:section URL in sync when the active
 * environment changes. The store only remembers the selection, so without rewriting the route
 * a refresh falls back to the environment encoded in the address bar.
 */

const SCOPED_SECTIONS = new Set([
  'overview',
  'http-rules',
  'templates',
  'method-rules',
  'mq',
  'cache',
  'logs',
  'debug',
  'agent',
  'active-rules',
  'activity',
  'recycle'
])

// Legacy flat routes have no scope params; switching environment there still moves the user to
// the scoped URL so the choice survives a refresh.
const LEGACY_SECTION_BY_NAME = {
  'http-rules': 'http-rules',
  'method-rules': 'method-rules',
  mq: 'mq',
  cache: 'cache',
  logs: 'logs',
  debug: 'debug',
  'agent-legacy': 'agent',
  'active-rules': 'active-rules',
  activity: 'activity',
  recycle: 'recycle',
  'templates-legacy': 'templates'
}

/** Section key a route belongs to, or null for global pages (projects/settings) and unknowns. */
export function resolveSection(route = {}) {
  const name = String(route.name || '')
  if (name.startsWith('scoped-')) {
    const section = name.slice('scoped-'.length)
    return SCOPED_SECTIONS.has(section) ? section : null
  }
  if (route.meta?.scoped && SCOPED_SECTIONS.has(route.meta.section)) {
    return route.meta.section
  }
  return LEGACY_SECTION_BY_NAME[name] || null
}

/**
 * Target location for the current page under another project/environment. Query (editRuleId,
 * fromLogId, returnTo, ...) and hash are preserved so the user keeps their context.
 */
export function envSwitchTarget(route = {}, projectCode, envCode) {
  const section = resolveSection(route)
  if (!section || !projectCode || !envCode) return null
  const target = { path: `/p/${projectCode}/e/${envCode}/${section}` }
  if (route.query && Object.keys(route.query).length) target.query = { ...route.query }
  if (route.hash) target.hash = route.hash
  return target
}

/**
 * Environment used by the router guard. An explicit URL code always wins (shareable links, and a
 * rewritten URL after switching); only URLs without a code fall back to the remembered/default
 * environment.
 */
export function pickScopedEnvironment(environments = [], environmentCode, preferredId = null) {
  if (environmentCode) {
    return environments.find((environment) => environment.code === environmentCode) || null
  }
  return environments.find((environment) => environment.id === preferredId)
    || environments.find((environment) => environment.isDefault)
    || environments[0]
    || null
}
