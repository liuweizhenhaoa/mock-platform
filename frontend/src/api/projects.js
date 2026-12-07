import api from './client'

export const listProjects = () => api.get('/projects')
export const createProject = (payload) => api.post('/projects', payload)
export const updateProject = (id, payload) => api.put(`/projects/${id}`, payload)
export const deleteProject = (id) => api.delete(`/projects/${id}`)
export const getStats = (id, params) => api.get(`/projects/${id}/stats`, { params })
export const getProjectTokens = (id) => api.get(`/projects/${id}/tokens`)
export const listAgents = (id) => api.get(`/projects/${id}/agents`)
export const revalidateAgents = (id, environment) =>
  api.post(`/projects/${id}/agents/revalidate`, null, { params: { environment } })
export const agentJarUrl = (id) => `/api/projects/${id}/agent/download`

export const rotateAgentToken = (id) => api.post(`/projects/${id}/agent-token/rotate`)
export const disableAgentToken = (id) => api.post(`/projects/${id}/agent-token/disable`)
export const enableAgentToken = (id) => api.post(`/projects/${id}/agent-token/enable`)

export const listEnvironments = (projectId) => api.get(`/projects/${projectId}/environments`)
export const createEnvironment = (projectId, payload) =>
  api.post(`/projects/${projectId}/environments`, payload)
export const updateEnvironment = (environmentId, payload) =>
  api.put(`/environments/${environmentId}`, payload)
export const setDefaultEnvironment = (environmentId) =>
  api.post(`/environments/${environmentId}/default`)
export const deleteEnvironment = (environmentId) => api.delete(`/environments/${environmentId}`)
