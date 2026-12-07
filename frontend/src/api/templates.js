import api from './client'

export const listRuleTemplates = (projectId) => api.get(`/projects/${projectId}/rule-templates`)

export const createRuleTemplate = (projectId, payload) =>
  api.post(`/projects/${projectId}/rule-templates`, payload)

export const deleteRuleTemplate = (projectId, templateId) =>
  api.delete(`/projects/${projectId}/rule-templates/${templateId}`)
