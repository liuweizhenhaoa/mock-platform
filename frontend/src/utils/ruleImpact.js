/**
 * 规则影响范围（R30）的展示口径：把 /http-rules/{ruleId}/impact 的只读聚合结果翻译成
 * 弹窗里的分组、标签与文案，全部是纯函数，便于单测，也保证弹窗与其它入口口径一致。
 */
import { formatDateTime } from './time.js'

export const IMPACT_WINDOW_OPTIONS = [
  { value: 1, label: '近 1 小时' },
  { value: 24, label: '近 24 小时' },
  { value: 168, label: '近 7 天' }
]

export const DEFAULT_IMPACT_WINDOW_HOURS = 24

const RISK_META = {
  HIGH: { label: '影响较高', tone: 'danger' },
  MEDIUM: { label: '有一定影响', tone: 'warn' },
  LOW: { label: '影响较低', tone: 'info' },
  NONE: { label: '无流量影响', tone: 'neutral' }
}

/** 风险等级 → 徽标文案与色调；后端给的 riskLabel 优先，缺失时用本地映射兜底。 */
export function impactRiskMeta(level, fallbackLabel = '') {
  const key = String(level || '').trim().toUpperCase()
  const meta = RISK_META[key] || { label: '', tone: 'neutral' }
  return {
    level: key || 'UNKNOWN',
    tone: meta.tone,
    label: fallbackLabel || meta.label || '未知'
  }
}

/** 弹窗窗口标签：1 / 24 / 168 小时。 */
export function impactWindowLabel(hours) {
  const match = IMPACT_WINDOW_OPTIONS.find((item) => item.value === Number(hours))
  return match ? match.label : `近 ${hours} 小时`
}

/** 规则标题行：METHOD path · 环境 · 生效状态。 */
export function impactRuleLine(impact) {
  if (!impact) return { method: '', path: '', environment: '', stateText: '', stateTone: 'neutral' }
  const environment = impact.environment ? `环境 ${impact.environment}` : '未知环境'
  let stateText = '未生效'
  let stateTone = 'neutral'
  if (impact.active) {
    stateText = '当前生效'
    stateTone = 'ok'
  } else if (!impact.enabled) {
    stateText = '已停用'
  } else if (impact.expiresAt) {
    stateText = '已过期'
  } else {
    stateText = '未生效'
  }
  return {
    method: impact.method || '',
    path: impact.path || '',
    environment,
    stateText,
    stateTone,
    targetHost: impact.targetHost || '',
    expiresAt: impact.expiresAt || null
  }
}

/** 近期流量一句话：命中次数、故障注入次数、最近命中时间。 */
export function impactTrafficText(impact) {
  const traffic = impact?.traffic
  if (!traffic) return ''
  const hours = traffic.windowHours ?? DEFAULT_IMPACT_WINDOW_HOURS
  const parts = [`近 ${hours} 小时命中 ${traffic.hits ?? 0} 次`]
  if ((traffic.faultHits ?? 0) > 0) parts.push(`其中故障注入 ${traffic.faultHits} 次`)
  if (traffic.lastHitAt) parts.push(`最近命中 ${formatDateTime(traffic.lastHitAt)}`)
  return parts.join('；')
}

/** 同接口其他规则：按平台真实匹配次序标出先匹配 / 停用后接管 / 排在后面 / 未生效。 */
export function competitorRows(impact) {
  const nextId = impact?.nextActive?.ruleId ?? null
  const rows = Array.isArray(impact?.competitors) ? impact.competitors : []
  return rows.map((row) => {
    let relation = '排在后面'
    let tone = 'neutral'
    if (row.evaluatedBefore) {
      relation = '先于它匹配'
      tone = 'warn'
    } else if (row.active && nextId !== null && Number(row.ruleId) === Number(nextId)) {
      relation = '停用后接管'
      tone = 'accent'
    } else if (!row.active) {
      relation = row.enabled ? '已过期' : '已停用'
    }
    return {
      ruleId: row.ruleId,
      ruleName: row.ruleName || `规则 #${row.ruleId}`,
      priority: row.priority ?? 0,
      enabled: Boolean(row.enabled),
      active: Boolean(row.active),
      evaluatedBefore: Boolean(row.evaluatedBefore),
      relation,
      tone
    }
  })
}

/** 场景引用列表：标出是否为当前生效场景。 */
export function scenarioRows(impact) {
  const rows = Array.isArray(impact?.scenarios) ? impact.scenarios : []
  return rows.map((row) => ({
    id: row.id,
    name: row.name || `场景 #${row.id}`,
    description: row.description || '',
    current: Boolean(row.current),
    tag: row.current ? '当前生效' : '未激活',
    tone: row.current ? 'ok' : 'neutral'
  }))
}

/** 最近命中证据：把路径、查询串与响应摘要拼成一行，时间按 Asia/Shanghai 展示。 */
export function recentHitRows(impact) {
  const rows = Array.isArray(impact?.traffic?.recent) ? impact.traffic.recent : []
  return rows.map((row) => ({
    logId: row.logId,
    traceId: row.traceId || '',
    clientTraceId: row.clientTraceId || '',
    timeText: row.createdAt ? formatDateTime(row.createdAt) : '-',
    requestText: `${row.method || ''} ${row.path || ''}${row.query ? `?${row.query}` : ''}`.trim(),
    responseSummary: row.responseSummary || ''
  }))
}

/** 停用 / 删除前的一句话风险提示是否存在接管规则。 */
export function impactNextActiveText(impact) {
  const next = impact?.nextActive
  if (next && next.ruleId !== null && next.ruleId !== undefined) {
    return `停用后由 #${next.ruleId}「${next.ruleName}」接管`
  }
  return '停用后没有后续生效规则接管，未命中时回落真实服务（/mock 入口返回 404）'
}
