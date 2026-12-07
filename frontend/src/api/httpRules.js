import api from './client'

export const listHttpRules = (projectId) => api.get(`/projects/${projectId}/http-rules`)
export const createHttpRule = (projectId, payload) => api.post(`/projects/${projectId}/http-rules`, payload)
export const updateHttpRule = (ruleId, payload) => api.put(`/http-rules/${ruleId}`, payload)
export const deleteHttpRule = (ruleId) => api.delete(`/http-rules/${ruleId}`)
