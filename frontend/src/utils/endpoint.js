const DEV_UI_PORTS = new Set(['5173', '4173', '4175'])

// Backend address shown to users and used for copyable endpoints.
// Vite dev/preview proxies /api and /mock to the backend, so window.location.origin
// would show the UI port instead of the real backend. Allow an explicit build-time
// override, otherwise fall back to the backend port or the current origin.
export const backendBaseUrl = (() => {
  const configured = (import.meta.env.VITE_BACKEND_BASE_URL || '').replace(/\/+$/, '')
  if (configured) return configured
  const { protocol, hostname, port } = window.location
  if (DEV_UI_PORTS.has(port)) return `${protocol}//${hostname}:8081`
  return window.location.origin
})()

export function mockBaseUrl(projectCode) {
  return projectCode ? `${backendBaseUrl}/mock/${projectCode}` : ''
}

// Turn a rule path into a concrete example: `*`/`**` become `example`,
// `{id}`/`{userId}` become `1`, other placeholders become `example`.
export function concreteMockPath(path) {
  if (!path) return '/'
  let result = String(path)
  result = result.replace(/\*\*+/g, 'example')
  result = result.replace(/\*(?!\*)/g, 'example')
  result = result.replace(/\{([^}/]+)\}/g, (_, name) => (/id$/i.test(name) ? '1' : 'example'))
  return result.startsWith('/') ? result : `/${result}`
}

export function exampleMockUrl(projectCode, path) {
  const base = mockBaseUrl(projectCode)
  if (!base) return ''
  const suffix = concreteMockPath(path)
  return `${base}${suffix === '/' ? '' : suffix}`
}

export function agentCommand({ projectCode, environmentCode, server = backendBaseUrl }) {
  const parts = [
    `-javaagent:mock-agent.jar=server=${server}`,
    `projectCode=${projectCode || '<项目编码>'}`
  ]
  if (environmentCode) parts.push(`environment=${environmentCode}`)
  return parts.join(',')
}

export function environmentHint(environmentCode) {
  return environmentCode
    ? `请求必须显式带 X-Mock-Env: ${environmentCode}`
    : 'X-Mock-Env 必填：缺少时返回 400 MISSING_ENV，不会回退默认环境'
}
