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

export const previewRecordingsToRules = (projectId, payload) =>
  api.post(`/projects/${projectId}/recordings/to-rules/preview`, payload)

export const commitRecordingsToRules = (projectId, payload) =>
  api.post(`/projects/${projectId}/recordings/to-rules`, payload)

export const previewHarImport = (projectId, payload) =>
  api.post(`/projects/${projectId}/recordings/har/preview`, payload)

export const commitHarImport = (projectId, payload) =>
  api.post(`/projects/${projectId}/recordings/har/import`, payload)

export const previewRecordingMethodRule = (projectId, recordingId, payload) =>
  api.post(`/projects/${projectId}/recordings/${recordingId}/method-rule/preview`, payload)

export const commitRecordingMethodRule = (projectId, recordingId, payload) =>
  api.post(`/projects/${projectId}/recordings/${recordingId}/method-rule`, payload)
