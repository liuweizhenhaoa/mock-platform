import api from './client'

export const listProjects = () => api.get('/projects')
export const createProject = (payload) => api.post('/projects', payload)
export const updateProject = (id, payload) => api.put(`/projects/${id}`, payload)
export const deleteProject = (id) => api.delete(`/projects/${id}`)
export const getStats = (id) => api.get(`/projects/${id}/stats`)
export const getProjectTokens = (id) => api.get(`/projects/${id}/tokens`)
export const listAgents = (id) => api.get(`/projects/${id}/agents`)

export const rotateAgentToken = (id) => api.post(`/projects/${id}/agent-token/rotate`)
export const disableAgentToken = (id) => api.post(`/projects/${id}/agent-token/disable`)
export const enableAgentToken = (id) => api.post(`/projects/${id}/agent-token/enable`)

export const listEnvironments = (projectId) => api.get(`/projects/${projectId}/environments`)
export const createEnvironment = (projectId, payload) =>
  api.post(`/projects/${projectId}/environments`, payload)
export const deleteEnvironment = (environmentId) => api.delete(`/environments/${environmentId}`)
