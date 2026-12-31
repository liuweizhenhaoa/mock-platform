import api from './client'

export const listProjects = () => api.get('/projects')
export const createProject = (payload, config = {}) => api.post('/projects', payload, config)
// 示例项目（R34）：一键生成电商下单链路示例（9 条规则 + 1 个场景），总是新建项目
export const createSampleProject = (config = {}) => api.post('/projects/sample', null, config)
export const updateProject = (id, payload, config = {}) => api.put(`/projects/${id}`, payload, config)
export const deleteProject = (id) => api.delete(`/projects/${id}`)
export const cloneProject = (id, payload = {}) => api.post(`/projects/${id}/clone`, payload)
export const getStats = (id, params) => api.get(`/projects/${id}/stats`, { params })
export const listAgents = (id) => api.get(`/projects/${id}/agents`)
export const getAgentRetention = (id) => api.get(`/projects/${id}/agents/retention`)
export const revalidateAgents = (id, environment) =>
  api.post(`/projects/${id}/agents/revalidate`, null, { params: { environment } })
export const agentJarUrl = (id) => `/api/projects/${id}/agent/download`

export const listEnvironments = (projectId) => api.get(`/projects/${projectId}/environments`)
export const createEnvironment = (projectId, payload) =>
  api.post(`/projects/${projectId}/environments`, payload)
export const updateEnvironment = (environmentId, payload) =>
  api.put(`/environments/${environmentId}`, payload)
export const setDefaultEnvironment = (environmentId) =>
  api.post(`/environments/${environmentId}/default`)
export const deleteEnvironment = (environmentId) => api.delete(`/environments/${environmentId}`)
export const cloneEnvironment = (environmentId, payload = {}) =>
  api.post(`/environments/${environmentId}/clone`, payload)
export const migrateEnvironment = (environmentId, payload = {}) =>
  api.post(`/environments/${environmentId}/migrate`, payload)
export const ensurePersonalEnvironment = (projectId) =>
  api.post(`/projects/${projectId}/environments/personal`)

export const listProjectMembers = (projectId) => api.get(`/projects/${projectId}/members`)
export const addProjectMember = (projectId, payload) =>
  api.post(`/projects/${projectId}/members`, payload)
export const updateProjectMember = (projectId, username, payload) =>
  api.put(`/projects/${projectId}/members/${encodeURIComponent(username)}`, payload)
export const removeProjectMember = (projectId, username) =>
  api.delete(`/projects/${projectId}/members/${encodeURIComponent(username)}`)

export const listEnvironmentMembers = (projectId, environmentId) =>
  api.get(`/projects/${projectId}/environments/${environmentId}/members`)
export const addEnvironmentMember = (projectId, environmentId, payload) =>
  api.post(`/projects/${projectId}/environments/${environmentId}/members`, payload)
export const updateEnvironmentMember = (projectId, environmentId, username, payload) =>
  api.put(
    `/projects/${projectId}/environments/${environmentId}/members/${encodeURIComponent(username)}`,
    payload
  )
export const removeEnvironmentMember = (projectId, environmentId, username) =>
  api.delete(
    `/projects/${projectId}/environments/${environmentId}/members/${encodeURIComponent(username)}`
  )
