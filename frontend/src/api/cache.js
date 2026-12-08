import api from './client'

const envParams = (environment) => (environment ? { environment } : {})

export const listCache = (projectId, environment) =>
  api.get(`/projects/${projectId}/cache`, { params: envParams(environment) })
export const setCache = (projectId, payload, environment) =>
  api.put(`/projects/${projectId}/cache`, payload, { params: envParams(environment) })
export const getCache = (projectId, key, environment) =>
  api.get(`/projects/${projectId}/cache/item`, { params: { key, ...envParams(environment) } })
export const deleteCache = (projectId, key, environment) =>
  api.delete(`/projects/${projectId}/cache/item`, { params: { key, ...envParams(environment) } })
export const flushCache = (projectId, environment) =>
  api.delete(`/projects/${projectId}/cache`, { params: envParams(environment) })
