/**
 * Cross-platform deep links shared by Mock / Radar / Check.
 *
 * Query keys are fixed (`batch`, `traceId`, `runId`); peer links always point at the peer root
 * with those keys. Base URLs are configurable via Vite env (`VITE_MOCK_BASE_URL`,
 * `VITE_RADAR_BASE_URL`, `VITE_CHECK_BASE_URL`) with local defaults, so no component embeds a
 * host or port.
 *
 * Receive side helpers parse only the three keys (blank / unknown keys are ignored) and build
 * the localStorage-backed global context, while `resolveLogPrefill` maps that context (or an
 * explicit route query) onto the invocation-log filters.
 */

export const DEEP_LINK_KEYS = ['batch', 'traceId', 'runId']
export const DEEP_LINK_STORAGE_KEY = 'mock.deepLink'

export const DEFAULT_PLATFORM_BASES = Object.freeze({
  mock: 'http://localhost:5173/',
  radar: 'http://127.0.0.1:8767/',
  check: 'http://127.0.0.1:8000/'
})

const PLATFORM_ENV_KEYS = Object.freeze({
  mock: 'VITE_MOCK_BASE_URL',
  radar: 'VITE_RADAR_BASE_URL',
  check: 'VITE_CHECK_BASE_URL'
})

// Route queries that belong to an explicit navigation (internal "查看本次日志" links etc.).
// When any of them is present it fully defines the prefill and stored context is not mixed in.
const LOG_FILTER_QUERY_KEYS = [
  'traceId',
  'batch',
  'tradeBatch',
  'headerName',
  'headerValue',
  'path',
  'ruleId',
  'type',
  'matched',
  'environment',
  'instanceId'
]

const BATCH_HEADER_NAMES = [
  'xtradebatch',
  'xbatchno',
  'xbatch',
  'batch',
  'batchno',
  'tradebatch'
]

const BATCH_BODY_KEYS = ['batchno', 'batch', 'tradebatch']

function readEnv() {
  try {
    return import.meta.env || {}
  } catch (error) {
    return {}
  }
}

function defaultStorage() {
  try {
    return typeof localStorage === 'undefined' ? null : localStorage
  } catch (error) {
    return null
  }
}

function textOf(value) {
  if (Array.isArray(value)) return textOf(value[0])
  if (typeof value === 'string') return value.trim()
  if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  return ''
}

function normalizeKey(name) {
  return String(name || '').trim().toLowerCase().replace(/[_-]/g, '')
}

export function emptyDeepLinkContext() {
  return { batch: '', traceId: '', runId: '' }
}

/** Keeps only the three shared keys; blanks, arrays-with-blank and unknown keys are ignored. */
export function pickDeepLinkParams(query = {}) {
  const picked = {}
  if (!query || typeof query !== 'object') return picked
  for (const key of DEEP_LINK_KEYS) {
    const value = textOf(query[key])
    if (value) picked[key] = value
  }
  return picked
}

/** Incoming values win per key; missing/blank fields keep what the context already had. */
export function mergeDeepLinkContext(current = {}, incoming = {}) {
  const next = emptyDeepLinkContext()
  for (const key of DEEP_LINK_KEYS) {
    next[key] = textOf(incoming[key]) || textOf(current[key])
  }
  return next
}

export function readDeepLinkContext(storage = defaultStorage()) {
  if (!storage) return emptyDeepLinkContext()
  try {
    const raw = storage.getItem(DEEP_LINK_STORAGE_KEY)
    if (!raw) return emptyDeepLinkContext()
    return mergeDeepLinkContext(emptyDeepLinkContext(), pickDeepLinkParams(JSON.parse(raw)))
  } catch (error) {
    return emptyDeepLinkContext()
  }
}

export function persistDeepLinkContext(context = {}, storage = defaultStorage()) {
  if (!storage) return
  try {
    const normalized = mergeDeepLinkContext(context, {})
    if (DEEP_LINK_KEYS.some((key) => normalized[key])) {
      storage.setItem(DEEP_LINK_STORAGE_KEY, JSON.stringify(normalized))
    } else {
      storage.removeItem(DEEP_LINK_STORAGE_KEY)
    }
  } catch (error) {
    // Private mode / quota errors must not break navigation.
  }
}

function normalizeBaseUrl(value, fallback) {
  const base = (textOf(value) || textOf(fallback)).replace(/\/+$/, '')
  return base ? `${base}/` : ''
}

export function resolvePlatformBase(platform, env = readEnv()) {
  const fallback = DEFAULT_PLATFORM_BASES[platform] || ''
  const envKey = PLATFORM_ENV_KEYS[platform]
  const configured = envKey ? env?.[envKey] : ''
  return normalizeBaseUrl(configured, fallback)
}

export function buildPlatformLink(platform, params = {}, options = {}) {
  const base = resolvePlatformBase(platform, options.env || readEnv())
  if (!base) return ''
  const search = new URLSearchParams()
  for (const key of DEEP_LINK_KEYS) {
    const value = textOf(params?.[key])
    if (value) search.append(key, value)
  }
  const query = search.toString()
  return query ? `${base}?${query}` : base
}

export function buildRadarLink(params = {}, env = readEnv()) {
  return buildPlatformLink('radar', params, { env })
}

export function buildCheckLink(params = {}, env = readEnv()) {
  return buildPlatformLink('check', params, { env })
}

export function buildMockLink(params = {}, env = readEnv()) {
  return buildPlatformLink('mock', params, { env })
}

/**
 * Filters prefilled into the invocation-log page. `runId` has no log column on Mock and is
 * ignored here. An explicit route query wins as a whole so internal jumps such as
 * "查看本次日志" never get AND-ed with a stale stored batch; navigating without such a query
 * (for example from the sidebar after landing on a deep link) applies the stored context.
 */
export function resolveLogPrefill(query = {}, context = {}) {
  const explicitQuery = LOG_FILTER_QUERY_KEYS.some((key) => textOf(query?.[key]))
  if (explicitQuery) {
    return {
      traceId: textOf(query.traceId),
      tradeBatch: textOf(query.batch) || textOf(query.tradeBatch)
    }
  }
  return {
    traceId: textOf(context.traceId),
    tradeBatch: textOf(context.batch)
  }
}

function headerEntries(source) {
  if (!source) return []
  if (typeof source === 'string') {
    return source
      .split('\n')
      .map((line) => {
        const index = line.indexOf(':')
        return index < 0
          ? [line.trim(), '']
          : [line.slice(0, index).trim(), line.slice(index + 1).trim()]
      })
      .filter(([name]) => name)
  }
  if (Array.isArray(source)) {
    return source
      .map((item) => (Array.isArray(item) ? item : [item?.name, item?.value]))
      .filter(([name]) => name)
  }
  if (typeof source === 'object') {
    return Object.entries(source)
  }
  return []
}

function findHeaderValue(source, normalizedNames) {
  const entries = headerEntries(source)
  for (const target of normalizedNames) {
    for (const [name, value] of entries) {
      if (normalizeKey(name) !== target) continue
      const text = textOf(value)
      if (text) return text
    }
  }
  return ''
}

function findBodyBatch(body) {
  if (!body) return ''
  let parsed = body
  if (typeof body === 'string') {
    const trimmed = body.trim()
    if (!trimmed.startsWith('{') && !trimmed.startsWith('[')) return ''
    try {
      parsed = JSON.parse(trimmed)
    } catch (error) {
      return ''
    }
  }
  if (!parsed || typeof parsed !== 'object') return ''

  const found = new Map()
  const visit = (node, depth) => {
    if (!node || typeof node !== 'object' || depth > 5) return
    if (Array.isArray(node)) {
      node.forEach((item) => visit(item, depth + 1))
      return
    }
    for (const [key, value] of Object.entries(node)) {
      const normalized = normalizeKey(key)
      if (BATCH_BODY_KEYS.includes(normalized) && !found.has(normalized)) {
        const text = textOf(value)
        if (text) found.set(normalized, text)
      }
      if (value && typeof value === 'object') visit(value, depth + 1)
    }
  }
  visit(parsed, 0)
  for (const key of BATCH_BODY_KEYS) {
    if (found.has(key)) return found.get(key)
  }
  return ''
}

/**
 * Finds the current batch number for the outbound Radar/Check links: explicit fields first,
 * then the X-Trade-Batch request/response header, then common batchNo fields in a JSON body.
 */
export function extractBatchNo({
  batch = '',
  tradeBatch = '',
  headerText = '',
  headers = null,
  responseHeaders = null,
  body = ''
} = {}) {
  return (
    textOf(batch)
    || textOf(tradeBatch)
    || findHeaderValue(headerText, BATCH_HEADER_NAMES)
    || findHeaderValue(headers, BATCH_HEADER_NAMES)
    || findHeaderValue(responseHeaders, BATCH_HEADER_NAMES)
    || findBodyBatch(body)
  )
}
