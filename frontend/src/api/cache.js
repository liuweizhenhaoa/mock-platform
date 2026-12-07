import api from './client'

export const listCache = (projectId) => api.get(`/projects/${projectId}/cache`)
export const setCache = (projectId, payload) => api.put(`/projects/${projectId}/cache`, payload)
export const getCache = (projectId, key) =>
  api.get(`/projects/${projectId}/cache/item`, { params: { key } })
export const deleteCache = (projectId, key) =>
  api.delete(`/projects/${projectId}/cache/item`, { params: { key } })
export const flushCache = (projectId) => api.delete(`/projects/${projectId}/cache`)
