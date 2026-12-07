import api from './client'

export const listMethodRules = (projectId) => api.get(`/projects/${projectId}/method-rules`)
export const createMethodRule = (projectId, payload) => api.post(`/projects/${projectId}/method-rules`, payload)
export const updateMethodRule = (ruleId, payload) => api.put(`/method-rules/${ruleId}`, payload)
export const deleteMethodRule = (ruleId) => api.delete(`/method-rules/${ruleId}`)
