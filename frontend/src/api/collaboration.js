import api, { READ_TIMEOUT_MS } from './client'

// Pages render inline error states for these reads, so skip the global toast.
const readOptions = { timeout: READ_TIMEOUT_MS, skipGlobalError: true }

export const getActiveRules = (projectId, environment) =>
  api.get(`/projects/${projectId}/active-rules`, { params: { environment }, ...readOptions })

export const emergencyStop = (projectId, environment, config = {}) =>
  api.post(`/projects/${projectId}/emergency-stop`, null, { params: { environment }, ...config })

// body 传 { httpRuleIds, methodRuleIds } 时走「历史全停·确认恢复」；不传保持原有按记录恢复。
export const emergencyRestore = (projectId, environment, config = {}, body = null) =>
  api.post(`/projects/${projectId}/emergency-restore`, body, { params: { environment }, ...config })

// 历史全停候选分页：面板预览每类最多 50 条，弹窗「加载其余候选」走这个端点补齐。
export const listEmergencyCandidates = (projectId, environment, page = 0, size = 200) =>
  api.get(`/projects/${projectId}/emergency-restore/candidates`,
    { params: { environment, page, size }, ...readOptions })

export const requestDisable = (projectId, resourceType, ruleId, reason, config = {}) =>
  api.post(`/projects/${projectId}/rules/${resourceType}/${ruleId}/request-disable`, { reason }, config)

export const enableRule = (projectId, resourceType, ruleId, { minutes = 60, permanent = false } = {}, config = {}) =>
  api.post(`/projects/${projectId}/rules/${resourceType}/${ruleId}/enable`, null,
    { params: { minutes, permanent }, ...config })

export const disableRule = (projectId, resourceType, ruleId, reason, config = {}) =>
  api.post(`/projects/${projectId}/rules/${resourceType}/${ruleId}/disable`, null, { params: { reason }, ...config })

export const listActivity = (projectId, params) =>
  api.get(`/projects/${projectId}/activity`, { params, ...readOptions })

// Audit download can scan more rows than a page; keep its errors inline like the list.
export const exportActivity = (projectId, params) =>
  api.get(`/projects/${projectId}/activity/export`, {
    params,
    responseType: 'blob',
    timeout: READ_TIMEOUT_MS * 3,
    skipGlobalError: true
  })

export const listRecycle = (projectId) => api.get(`/projects/${projectId}/recycle`)
export const restoreRecycleItem = (projectId, itemId, config = {}) =>
  api.post(`/projects/${projectId}/recycle/${itemId}/restore`, null, config)
export const purgeRecycleItem = (projectId, itemId, config = {}) =>
  api.delete(`/projects/${projectId}/recycle/${itemId}`, config)

export const listVersions = (projectId, resourceType, ruleId) =>
  api.get(`/projects/${projectId}/rules/${resourceType}/${ruleId}/versions`)
export const getVersionDiff = (projectId, resourceType, ruleId, versionId, against) =>
  api.get(`/projects/${projectId}/rules/${resourceType}/${ruleId}/versions/${versionId}/diff`, {
    params: { against }
  })
export const rollbackVersion = (projectId, resourceType, ruleId, versionId) =>
  api.post(`/projects/${projectId}/rules/${resourceType}/${ruleId}/versions/${versionId}/rollback`)

export const updateWebhook = (projectId, url, config = {}) =>
  api.put(`/projects/${projectId}/webhook`, { url }, config)
