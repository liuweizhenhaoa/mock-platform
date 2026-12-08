import api, { READ_TIMEOUT_MS } from './client'

// The list page renders an inline error state, so skip the global toast.
const readOptions = { timeout: READ_TIMEOUT_MS, skipGlobalError: true }

export const listLogs = (projectId, params) =>
  api.get(`/projects/${projectId}/logs`, { params, ...readOptions })
export const getLog = (projectId, logId) => api.get(`/projects/${projectId}/logs/${logId}`)

// CSV export can legitimately take longer than a list request; keep errors inline on the page.
export const exportLogs = (projectId, params) =>
  api.get(`/projects/${projectId}/logs/export`, {
    params,
    responseType: 'blob',
    timeout: READ_TIMEOUT_MS * 3,
    skipGlobalError: true
  })
