import api from './client'

export const listLogs = (projectId, params) => api.get(`/projects/${projectId}/logs`, { params })
export const getLog = (projectId, logId) => api.get(`/projects/${projectId}/logs/${logId}`)
