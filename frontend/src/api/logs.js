import api from './client'

export const listLogs = (projectId, params) => api.get(`/projects/${projectId}/logs`, { params })
