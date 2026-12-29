import api from './client'

export const listMethodRules = (projectId) => api.get(`/projects/${projectId}/method-rules`)
export const createMethodRule = (projectId, payload, force = false) =>
  api.post(`/projects/${projectId}/method-rules`, payload, { params: { force } })
export const updateMethodRule = (ruleId, payload, force = false) =>
  api.put(`/method-rules/${ruleId}`, payload, { params: { force } })
export const cloneMethodRule = (ruleId, payload = {}) =>
  api.post(`/method-rules/${ruleId}/clone`, payload)
export const deleteMethodRule = (ruleId) => api.delete(`/method-rules/${ruleId}`)
export const evaluateMethodRule = (projectId, payload) =>
  api.post(`/projects/${projectId}/method-rules/evaluate`, payload, { skipGlobalError: true })
