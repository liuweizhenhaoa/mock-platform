import api from './client'

// 场景化 Case 组合（backlog #2 / R21）：环境的「当前生效场景」是每环境一份的平台级开关。
export const listScenarios = (projectId, environment) =>
  api.get(`/projects/${projectId}/scenarios`, { params: { environment } })

export const createScenario = (projectId, payload) =>
  api.post(`/projects/${projectId}/scenarios`, payload)

export const updateScenario = (projectId, scenarioId, payload) =>
  api.put(`/projects/${projectId}/scenarios/${scenarioId}`, payload)

export const deleteScenario = (projectId, scenarioId) =>
  api.delete(`/projects/${projectId}/scenarios/${scenarioId}`)

// scenarioId 传 null 表示停用：任何环境都允许；启用在生产环境会被后端拒绝。
export const setActiveScenario = (projectId, environment, scenarioId) =>
  api.put(`/projects/${projectId}/scenarios/active`, { scenarioId }, { params: { environment } })
