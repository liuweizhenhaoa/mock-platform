/**
 * Human-readable text for the miss/mismatch codes stored on invocation logs and returned by
 * the mock endpoint. Kept in one place so the overview, log pages and debug console never
 * drift apart or leak raw codes like NO_RULE to end users.
 */
export const MISS_REASON_TEXT = {
  NO_RULE: '当前环境没有匹配规则：规则可能未创建、已停用或已过期。',
  NO_RULE_MATCHED: '当前环境下没有规则匹配这个请求。',
  PATH_MISMATCH: '请求路径与规则路径不一致。',
  METHOD_MISMATCH: '请求方法与规则配置的方法不一致。',
  QUERY_MISMATCH: '路径命中了规则，但 Query 参数条件不匹配。',
  HEADER_MISMATCH: '请求头条件不匹配，检查是否缺少规则要求的 Header。',
  HEADERS_MISMATCH: '请求头条件不匹配，检查是否缺少规则要求的 Header。',
  IP_MISMATCH: '来源 IP 不在规则允许的范围内。',
  BODY_MISMATCH: '请求体与规则配置的 Body 条件不匹配。',
  BODY_INVALID: '请求体无法按规则要求解析。',
  BODY_TOO_LARGE: '请求体超过规则允许的大小。',
  ENV_NOT_FOUND: 'X-Mock-Env 环境编码不存在或当前账号无权访问（编码区分大小写）。',
  MISSING_ENV: '请求缺少 X-Mock-Env 头：Mock 不会自动使用默认环境，请显式传入环境编码（例如 X-Mock-Env: dev）。',
  NO_DEFAULT_ENVIRONMENT: '请求缺少 X-Mock-Env 头，且项目没有默认环境，无法选择 Mock 环境。',
  PRODUCTION_ENVIRONMENT: '当前环境标记为生产环境，平台禁止 Mock。',
  PROJECT_NOT_FOUND: '项目编码不存在，请检查入口 URL。',
  DELAY_INTERRUPTED: 'Mock 延迟被中断，规则没有返回预期响应。',
  RULE_DISABLED: '匹配到的规则已停用。',
  EXPIRED: '匹配到的规则已过期。'
}

/** Maps a stored code to text. Unknown codes stay visible instead of being hidden. */
export function missReasonText(code) {
  if (code === null || code === undefined || code === '') return ''
  const key = String(code).trim().toUpperCase()
  return MISS_REASON_TEXT[key] || String(code)
}

/** A log row may have no missReason (legacy rows); use a neutral explanation in that case. */
export function logMissText(log) {
  if (!log) return ''
  return log.missReason ? missReasonText(log.missReason) : '未命中任何生效规则'
}
