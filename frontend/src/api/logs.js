import api, { READ_TIMEOUT_MS } from './client'

// The list page renders an inline error state, so skip the global toast.
const readOptions = { timeout: READ_TIMEOUT_MS, skipGlobalError: true }

export const listLogs = (projectId, params) =>
  api.get(`/projects/${projectId}/logs`, { params, ...readOptions })
export const getLog = (projectId, logId) => api.get(`/projects/${projectId}/logs/${logId}`)

// 重放走真实调用链（HTTP 故障规则最长挂起 60s），超时必须大于后端重放窗口；结果在页面内渲染。
export const replayLogs = (projectId, logIds) =>
  api.post(`/projects/${projectId}/logs/replay`, { logIds }, { timeout: 75000, skipGlobalError: true })

// CSV export can legitimately take longer than a list request; keep errors inline on the page.
export const exportLogs = (projectId, params) =>
  api.get(`/projects/${projectId}/logs/export`, {
    params,
    responseType: 'blob',
    timeout: READ_TIMEOUT_MS * 3,
    skipGlobalError: true
  })

// 请求级追踪解释（R28）：按追踪号还原命中规则 / 未命中原委；错误在弹窗内展示。
export const fetchRequestTrace = (projectId, traceId) =>
  api.get(`/projects/${projectId}/trace/${encodeURIComponent(traceId)}`,
    { timeout: READ_TIMEOUT_MS, skipGlobalError: true })
