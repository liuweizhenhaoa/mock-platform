import api from './client'

// Saving a rule serialises the whole response body plus a version snapshot, so a large
// formatted body can legitimately take longer than the global 20s read budget.
const SAVE_TIMEOUT_MS = 60000

export const listHttpRules = (projectId) => api.get(`/projects/${projectId}/http-rules`)
export const createHttpRule = (projectId, payload, force = false) =>
  api.post(`/projects/${projectId}/http-rules`, payload,
    { params: { force }, timeout: SAVE_TIMEOUT_MS })
export const updateHttpRule = (ruleId, payload, force = false) =>
  api.put(`/http-rules/${ruleId}`, payload, { params: { force }, timeout: SAVE_TIMEOUT_MS })
export const deleteHttpRule = (ruleId) => api.delete(`/http-rules/${ruleId}`)
export const cloneHttpRule = (ruleId, payload = {}) =>
  api.post(`/http-rules/${ruleId}/clone`, payload)

// Batch Mock wizard: preview, atomic create, atomic condition/response updates.
export const previewBatchHttpRules = (projectId, payload) =>
  api.post(`/projects/${projectId}/http-rules/batch/preview`, payload, { timeout: SAVE_TIMEOUT_MS })

export const createBatchHttpRules = (projectId, payload, options = {}) => {
  const force = options.force === true
  const idempotencyKey = options.idempotencyKey || payload?.idempotencyKey || ''
  return api.post(`/projects/${projectId}/http-rules/batch`, payload, {
    params: { force, ...(idempotencyKey ? { idempotencyKey } : {}) },
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
    timeout: SAVE_TIMEOUT_MS
  })
}

export const updateBatchConditions = (projectId, payload) =>
  api.post(`/projects/${projectId}/http-rules/batch/conditions`, payload, { timeout: SAVE_TIMEOUT_MS })

export const updateBatchResponse = (projectId, payload) =>
  api.post(`/projects/${projectId}/http-rules/batch/response`, payload, { timeout: SAVE_TIMEOUT_MS })

// 批量回滚（backlog #5）：applied 批次带 undoBatchId，先预览改前/现在，再执行只还原范围内字段。
export const previewBatchUndo = (projectId, batchId) =>
  api.post(`/projects/${projectId}/http-rules/batch/undo/preview`, { batchId }, { timeout: SAVE_TIMEOUT_MS })

export const commitBatchUndo = (projectId, batchId) =>
  api.post(`/projects/${projectId}/http-rules/batch/undo`, { batchId }, { timeout: SAVE_TIMEOUT_MS })

export const getHttpRuleSequenceState = (ruleId) =>
  api.get(`/http-rules/${ruleId}/sequence`)
export const resetHttpRuleSequence = (ruleId) =>
  api.post(`/http-rules/${ruleId}/sequence/reset`)

const openApiForm = (file, options = {}) => {
  const form = new FormData()
  form.append('file', file)
  form.append('environmentId', String(options.environmentId))
  form.append('onlyWithExample', String(options.onlyWithExample === true))
  form.append('includeMatchConditions', String(options.includeMatchConditions === true))
  form.append('stripBasePath', String(options.stripBasePath === true))
  if (options.expiresAt) form.append('expiresAt', options.expiresAt)
  if (options.specHash) form.append('specHash', options.specHash)
  if (options.conflictStrategy) form.append('conflictStrategy', options.conflictStrategy)
  ;(options.include || []).forEach((key) => form.append('include', key))
  return form
}

// Parsing up to 20MB documents can exceed the default 20s budget.
export const previewOpenApiImport = (projectId, file, options) =>
  api.post(`/projects/${projectId}/http-rules/import/openapi/preview`,
    openApiForm(file, options), { timeout: 60000 })

export const executeOpenApiImport = (projectId, file, options) =>
  api.post(`/projects/${projectId}/http-rules/import/openapi/execute`,
    openApiForm(file, options), { timeout: 60000 })

export const exportOpenApiDocument = (projectId, environment) =>
  api.get(`/projects/${projectId}/http-rules/export/openapi`,
    { params: { environment }, responseType: 'blob', timeout: 30000 })

export const exportPostmanCollection = (projectId, environment) =>
  api.get(`/projects/${projectId}/http-rules/export/postman`,
    { params: { environment }, responseType: 'blob', timeout: 30000 })

export const getHttpRuleDiagnostics = (projectId, environment) =>
  api.get(`/projects/${projectId}/http-rules/diagnostics`, { params: { environment } })

// 近 24h 命中聚合：一个环境一次读，返回按规则/接口/具体 URL 折叠好的次数与最近证据。
export const getHttpRuleHitStats = (projectId, environment, hours) =>
  api.get(`/projects/${projectId}/http-rules/hit-stats`, { params: { environment, hours } })

// 时间趋势：按小时/分钟分桶的命中、未命中、故障注入序列；ruleIds/paths 用于下钻。
export const getHitTrend = (projectId, environment, options = {}) => {
  const params = { environment, granularity: options.granularity || 'hour' }
  if (options.hours) params.hours = options.hours
  if (options.ruleIds?.length) params.ruleIds = options.ruleIds.join(',')
  if (options.paths?.length) params.paths = options.paths.join(',')
  return api.get(`/projects/${projectId}/http-rules/hit-trend`, { params })
}

export const previewOpenApiCoverage = (projectId, file, environmentId) => {
  const form = new FormData()
  form.append('file', file)
  form.append('environmentId', String(environmentId))
  return api.post(`/projects/${projectId}/http-rules/coverage/openapi`, form,
    { timeout: 60000 })
}

// 契约同步：把覆盖率报告变成动作。三个动作各自独立开关，写路径复用规则服务（版本/审计/生产门禁）。
export const syncOpenApiContract = (projectId, file, environmentId, options = {}) => {
  const form = new FormData()
  form.append('file', file)
  form.append('environmentId', String(environmentId))
  form.append('createMissing', String(options.createMissing !== false))
  form.append('updateChanged', String(options.updateChanged === true))
  form.append('disableExtra', String(options.disableExtra === true))
  return api.post(`/projects/${projectId}/http-rules/contract/sync`, form,
    { timeout: 60000 })
}

export const validateOpenApiContract = (projectId, file, environmentId) => {
  const form = new FormData()
  form.append('file', file)
  form.append('environmentId', String(environmentId))
  return api.post(`/projects/${projectId}/http-rules/contract/openapi`, form,
    { timeout: 60000 })
}

// 规则影响范围（R30）：谁在依赖这条规则——场景引用、同接口接管规则、近 N 小时流量与最近命中证据。
export const getHttpRuleImpact = (projectId, ruleId, hours) =>
  api.get(`/projects/${projectId}/http-rules/${ruleId}/impact`, {
    params: hours ? { hours } : {}
  })

// 规则责任人（R31）：只改治理字段，不影响匹配，不写版本快照；空串表示清除显式责任人。
export const setHttpRuleOwner = (ruleId, owner) =>
  api.put(`/http-rules/${ruleId}/owner`, { owner: owner || '' })

// 过期提醒（R31）：当前环境近 days 天内已过期 / 即将过期的生效规则，按责任人分组，只读。
export const getExpiryReminders = (projectId, environment, days = 7) =>
  api.get(`/projects/${projectId}/http-rules/expiry-reminders`, {
    params: { environment, days }
  })

// 重复规则检测（R33）：当前环境生效规则里的完全重复、被更宽规则遮蔽、响应相同副本，只读。
export const getDuplicateRules = (projectId, environment) =>
  api.get(`/projects/${projectId}/http-rules/duplicates`, { params: { environment } })

// 契约漂移主动提示（R35）：用最近一次契约同步保存的快照与当前环境规则比对，只读。
export const getContractDriftStatus = (projectId, environment) =>
  api.get(`/projects/${projectId}/http-rules/contract/status`, { params: { environment } })
