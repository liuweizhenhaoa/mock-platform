import api from './client'

const envParams = (environment) => (environment ? { environment } : {})

export const listTopics = (projectId) => api.get(`/projects/${projectId}/mq/topics`)
export const createTopic = (projectId, payload) => api.post(`/projects/${projectId}/mq/topics`, payload)
export const deleteTopic = (topicId) => api.delete(`/mq/topics/${topicId}`)

export const listMqRules = (topicId, environment) =>
  api.get(`/mq/topics/${topicId}/rules`, { params: envParams(environment) })
export const createMqRule = (topicId, payload) => api.post(`/mq/topics/${topicId}/rules`, payload)
export const updateMqRule = (ruleId, payload) => api.put(`/mq/rules/${ruleId}`, payload)
export const cloneMqRule = (ruleId, payload = {}) => api.post(`/mq/rules/${ruleId}/clone`, payload)
export const deleteMqRule = (ruleId) => api.delete(`/mq/rules/${ruleId}`)

export const publishMessage = (topicId, payload, environment) =>
  api.post(`/mq/topics/${topicId}/publish`, payload, { params: envParams(environment) })
export const consumeMessages = (topicId) => api.post(`/mq/topics/${topicId}/consume`)
export const listMessages = (topicId, limit = 100) =>
  api.get(`/mq/topics/${topicId}/messages`, { params: { limit } })
