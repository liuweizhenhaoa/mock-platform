import api from './client'

export const listRuleTemplates = (projectId) => api.get(`/projects/${projectId}/rule-templates`)

export const createRuleTemplate = (projectId, payload) =>
  api.post(`/projects/${projectId}/rule-templates`, payload)

export const updateRuleTemplate = (projectId, templateId, payload) =>
  api.put(`/projects/${projectId}/rule-templates/${templateId}`, payload)

export const listRuleTemplateVersions = (projectId, templateId) =>
  api.get(`/projects/${projectId}/rule-templates/${templateId}/versions`)

export const deleteRuleTemplate = (projectId, templateId) =>
  api.delete(`/projects/${projectId}/rule-templates/${templateId}`)

export const exportRuleTemplates = (projectId) =>
  api.get(`/projects/${projectId}/rule-templates/export`, { responseType: 'blob' })

export const dryRunRuleTemplateImport = (projectId, file) => {
  const form = new FormData()
  form.append('file', file)
  return api.post(`/projects/${projectId}/rule-templates/import/dry-run`, form, {
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}

export const executeRuleTemplateImport = (projectId, file, mode) => {
  const form = new FormData()
  form.append('file', file)
  form.append('mode', mode)
  return api.post(`/projects/${projectId}/rule-templates/import/execute`, form, {
    headers: { 'Content-Type': 'multipart/form-data' }
  })
}
