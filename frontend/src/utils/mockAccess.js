import { exampleMockUrl } from './endpoint'

export const MOCK_ENV_HEADER = 'X-Mock-Env'

/**
 * One place for every copyable /mock entry so the URL, curl and fetch snippets
 * always agree on the path and on whether X-Mock-Env is present.
 *
 * X-Mock-Env is mandatory for /mock/** requests: a missing header is rejected
 * with 400 MISSING_ENV and never falls back to the default environment. Every
 * snippet therefore keeps the header and says so in a comment.
 */
export function buildMockUrl(projectCode, path = '', query = '') {
  const url = exampleMockUrl(projectCode, path)
  if (!url) return ''
  return query ? `${url}${url.includes('?') ? '&' : '?'}${query}` : url
}

function normalizeHeaders(headers) {
  if (Array.isArray(headers)) {
    return headers
      .filter((header) => header && header.name)
      .map((header) => ({ name: String(header.name), value: String(header.value ?? '') }))
  }
  return Object.entries(headers || {}).map(([name, value]) => ({
    name: String(name),
    value: String(value ?? '')
  }))
}

function effectiveHeaders(headers, { method, body, contentType, envCode }) {
  const normalized = normalizeHeaders(headers)
    // X-Mock-Env is a platform header; the selected environment must win.
    .filter((header) => header.name.toLowerCase() !== MOCK_ENV_HEADER.toLowerCase())
  const result = []
  if (envCode) result.push({ name: MOCK_ENV_HEADER, value: envCode })
  const hasBodyMethod = method !== 'GET' && method !== 'HEAD'
  if (hasBodyMethod && contentType
    && !normalized.some((header) => header.name.toLowerCase() === 'content-type')) {
    result.push({ name: 'Content-Type', value: contentType })
  }
  result.push(...normalized)
  return { headers: result, hasBody: hasBodyMethod && Boolean(body) }
}

function shellQuote(value) {
  return `'${String(value ?? '').replace(/'/g, "'\\''")}'`
}

function jsString(value) {
  return JSON.stringify(String(value ?? ''))
}

function envComment(isDefaultEnvironment, envCode) {
  if (!envCode) return ''
  // Keep the note for default environments too: the header is never optional.
  return isDefaultEnvironment
    ? `环境头必填：${MOCK_ENV_HEADER}: ${envCode}（默认环境也不会自动回退）`
    : `${MOCK_ENV_HEADER}: ${envCode} 必填，缺少会返回 400 MISSING_ENV`
}

function buildCurl({ url, method, envCode, isDefaultEnvironment, headers, body, contentType, note }) {
  if (!url) return ''
  const { headers: finalHeaders, hasBody } = effectiveHeaders(headers, {
    method, body, contentType, envCode
  })
  const lines = []
  if (note) lines.push(`# ${note}`)
  const comment = envComment(isDefaultEnvironment, envCode)
  if (comment) lines.push(`# ${comment}`)
  lines.push(`curl -X ${method} ${shellQuote(url)}`)
  for (const header of finalHeaders) {
    lines.push(`  -H ${shellQuote(`${header.name}: ${header.value}`)}`)
  }
  if (hasBody) lines.push(`  --data-raw ${shellQuote(body)}`)
  return lines.join(' \\\n')
}

function buildFetch({ url, method, envCode, isDefaultEnvironment, headers, body, contentType, note }) {
  if (!url) return ''
  const { headers: finalHeaders, hasBody } = effectiveHeaders(headers, {
    method, body, contentType, envCode
  })
  const lines = []
  if (note) lines.push(`// ${note}`)
  const comment = envComment(isDefaultEnvironment, envCode)
  if (comment) lines.push(`// ${comment}`)
  lines.push(`fetch(${jsString(url)}, {`)
  lines.push(`  method: ${jsString(method)},`)
  if (finalHeaders.length) {
    lines.push('  headers: {')
    for (const header of finalHeaders) {
      lines.push(`    ${jsString(header.name)}: ${jsString(header.value)},`)
    }
    lines.push('  },')
  }
  if (hasBody) lines.push(`  body: ${jsString(body)},`)
  lines.push('})')
  lines.push('  .then(async (res) => console.log(res.status, await res.text()));')
  return lines.join('\n')
}

/**
 * @param {object} options
 * @param {string} options.projectCode
 * @param {string} [options.path]
 * @param {string} [options.query] already encoded query string
 * @param {string} [options.method] HTTP method; ANY is treated as GET by callers
 * @param {string} [options.envCode]
 * @param {boolean} [options.isDefaultEnvironment]
 * @param {Array|object} [options.headers] match headers for the rule
 * @param {string} [options.body]
 * @param {string} [options.contentType]
 * @param {string} [options.note] extra comment line (e.g. probe outgoing host)
 */
export function buildAccessSnippets({
  projectCode,
  path = '',
  query = '',
  method = 'GET',
  envCode = '',
  isDefaultEnvironment = false,
  headers = [],
  body = '',
  contentType = '',
  note = ''
}) {
  const url = buildMockUrl(projectCode, path, query)
  const requestMethod = method === 'ANY' ? 'GET' : (method || 'GET')
  const base = {
    url,
    method: requestMethod,
    envCode,
    isDefaultEnvironment: Boolean(isDefaultEnvironment),
    headers,
    body,
    contentType,
    note
  }
  return {
    url,
    curl: buildCurl(base),
    fetch: buildFetch(base)
  }
}
