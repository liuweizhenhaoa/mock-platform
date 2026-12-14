import api from './client'

export const listRecordings = (projectId, environment) =>
  api.get(`/projects/${projectId}/recordings`, { params: { environment } })

export const updateRecordingSettings = (projectId, environment, enabled) =>
  api.put(`/projects/${projectId}/recording-settings`, { enabled },
    { params: { environment } })

export const deleteRecording = (recordingId) =>
  api.delete(`/recordings/${recordingId}`)

export const clearRecordings = (projectId, environment) =>
  api.delete(`/projects/${projectId}/recordings`, { params: { environment } })

export const generateRecordingRule = (recordingId, allowDuplicate = false) =>
  api.post(`/recordings/${recordingId}/generate-rule`, null,
    { params: { allowDuplicate } })
