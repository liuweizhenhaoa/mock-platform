// HAR 流量文件导入（backlog / R27）的纯函数：本地文件文本校验、载荷构建、原因码文案与摘要。
// 与后端 HarImportService 的校验语义一一对应，改任何一边都要跑双端门禁。

import { STRATEGY_OPTIONS } from './recordingsToRules'

export const MAX_HAR_ENTRIES = 200

export const HAR_REASON_TITLES = {
  INVALID_ENTRY: 'HAR 条目格式不合法（缺 request.url）',
  UNSUPPORTED_URL: '只支持 http/https 请求的记录',
  NO_RESPONSE: '没有响应（请求失败或未完成）',
  RESPONSE_SKIPPED: '缺少响应体（content）',
  RESPONSE_BINARY: '响应是二进制内容，不适合转 mock',
  RESPONSE_TOO_LARGE: '响应体超过 2MB',
  INVALID_PATH: '路径为空、只到站点根或超长',
  BATCH_DUPLICATE: 'HAR 内重复（同 method+path+目标服务，只保留最后一条）',
  EXISTING_RULE: '已存在同 method+path+目标服务的规则',
  EXISTING_COMPLEX: '已有规则带响应序列 / 故障注入，禁止覆盖',
  CANDIDATE_INVALID: '生成的规则未通过校验'
}

export function harReasonTitle(code) {
  return HAR_REASON_TITLES[code] || code || '已跳过'
}

// 解析并前置校验用户选择的 .har 文本（与后端 requireEntries 的 400 文案保持一致）。
// 返回 { har, entryCount } 或 { error }。
export function parseHarText(text) {
  const raw = typeof text === 'string' ? text.trim() : ''
  if (!raw) return { error: '请粘贴 HAR JSON 或选择浏览器导出的 .har 文件' }
  let har
  try {
    har = JSON.parse(raw)
  } catch (error) {
    return { error: `不是合法的 JSON：${error?.message || '解析失败'}` }
  }
  if (!har || typeof har !== 'object' || Array.isArray(har)) {
    return { error: 'HAR 文件格式不合法：请求体需要是 HAR JSON 对象' }
  }
  const log = har.log
  if (!log || typeof log !== 'object' || Array.isArray(log)) {
    return { error: 'HAR 文件格式不合法：缺少 log 对象' }
  }
  const entries = log.entries
  if (!Array.isArray(entries)) {
    return { error: 'HAR 文件格式不合法：缺少 log.entries 数组' }
  }
  if (!entries.length) {
    return { error: 'HAR 里没有可导入的请求记录（log.entries 为空）' }
  }
  if (entries.length > MAX_HAR_ENTRIES) {
    return { error: `一次最多导入 ${MAX_HAR_ENTRIES} 条 HAR 记录（当前 ${entries.length} 条）` }
  }
  return { har, entryCount: entries.length }
}

// 构建预检 / 提交载荷。返回 { payload } 或 { error }。
export function buildHarPayload(environmentId, har, strategy = 'skip') {
  if (!environmentId) return { error: '缺少环境信息，请先选择项目环境' }
  if (!har) return { error: '请先提供 HAR 文件内容' }
  const conflictStrategy = STRATEGY_OPTIONS.some((option) => option.value === strategy)
    ? strategy
    : 'skip'
  return { payload: { environmentId, har, conflictStrategy } }
}

// 只要候选数量 > 0 就允许提交（提交按钮文案用）
export function harWriteCount(preview) {
  const stats = preview?.stats || {}
  return (Number(stats.creates) || 0) + (Number(stats.updates) || 0)
}

// 预检 / 结果统计摘要
export function harSummary(stats) {
  const s = stats || {}
  return `扫描 ${Number(s.requested) || 0} 条 · 新建 ${Number(s.creates) || 0} 条`
    + ` · 覆盖 ${Number(s.updates) || 0} 条 · 跳过 ${Number(s.skipped) || 0} 条`
}

// 结果页行文案：created / updated
export function harResultActionLabel(action) {
  if (action === 'updated') return '已覆盖'
  if (action === 'created') return '已新建'
  return action || '已写入'
}
