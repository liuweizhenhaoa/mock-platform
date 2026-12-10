import api from './client'

export const listHttpRules = (projectId) => api.get(`/projects/${projectId}/http-rules`)
export const createHttpRule = (projectId, payload, force = false) =>
  api.post(`/projects/${projectId}/http-rules`, payload, { params: { force } })
export const updateHttpRule = (ruleId, payload, force = false) =>
  api.put(`/http-rules/${ruleId}`, payload, { params: { force } })
export const deleteHttpRule = (ruleId) => api.delete(`/http-rules/${ruleId}`)
export const cloneHttpRule = (ruleId, payload = {}) =>
  api.post(`/http-rules/${ruleId}/clone`, payload)
