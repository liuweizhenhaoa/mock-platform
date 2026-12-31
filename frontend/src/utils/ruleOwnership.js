/**
 * 规则责任人与过期提醒（R31）的展示口径：责任人归一化校验、责任人来源文案、
 * 提醒窗口选项与剩余时间文案。纯函数，便于单测，也保证弹窗与编辑器的口径一致。
 */
export const RULE_OWNER_MAX_LENGTH = 64

export const EXPIRY_WINDOW_OPTIONS = [
  { value: 1, label: '1 天内' },
  { value: 7, label: '7 天内' },
  { value: 30, label: '30 天内' }
]

const OWNER_SOURCE_LABEL = {
  RULE: '规则责任人',
  ENVIRONMENT: '环境责任人',
  PROJECT: '项目负责人',
  NONE: '未指定责任人'
}

/** 责任人输入归一化：去首尾空白，空串转 ''。 */
export function normalizeRuleOwner(value) {
  if (value === null || value === undefined) return ''
  return String(value).trim()
}

/** 责任人校验：返回错误文案，合法返回空串。 */
export function ruleOwnerError(value) {
  const owner = normalizeRuleOwner(value)
  if (owner.length > RULE_OWNER_MAX_LENGTH) return `责任人最多 ${RULE_OWNER_MAX_LENGTH} 个字符`
  if (/[\u0000-\u001f\u007f]/.test(owner)) return '责任人不能包含换行或控制字符'
  return ''
}

/** 责任人来源 → 中文口径。 */
export function ownerSourceLabel(source) {
  return OWNER_SOURCE_LABEL[String(source || '').toUpperCase()] || '未指定责任人'
}

/** 提醒条目上的责任人文案：有名字时「alice（规则责任人）」，否则「未指定责任人」。 */
export function reminderOwnerText(item) {
  if (!item || !item.owner) return '未指定责任人'
  return `${item.owner}（${ownerSourceLabel(item.ownerSource)}）`
}

/** 到期状态徽标文案与色调。 */
export function expiryStateMeta(state) {
  return state === 'EXPIRED'
    ? { label: '已过期', tone: 'danger' }
    : { label: '即将到期', tone: 'warn' }
}

function humanSpan(totalMinutes) {
  const minutes = Math.max(1, Math.floor(totalMinutes))
  if (minutes < 60) return `${minutes} 分钟`
  const hours = Math.floor(minutes / 60)
  if (hours < 48) return `${hours} 小时`
  const days = Math.floor(hours / 24)
  const restHours = hours % 24
  return restHours > 0 ? `${days} 天 ${restHours} 小时` : `${days} 天`
}

/** 距到期还有多久 / 已过期多久：按 expiresAt 与当前时间计算，可注入 now 便于测试。 */
export function expiryRemainingText(item, nowMs = Date.now()) {
  if (!item || !item.expiresAt) return '-'
  const expiresAtMs = new Date(item.expiresAt).getTime()
  if (Number.isNaN(expiresAtMs)) return '-'
  const diffMs = expiresAtMs - nowMs
  const span = humanSpan(Math.abs(diffMs) / 60000)
  return diffMs <= 0 ? `已过期 ${span}` : `剩 ${span}`
}

/** 提醒头部的汇总文案：共 N 条（已过期 X · 即将到期 Y），并标注未指定责任人数量。 */
export function reminderSummaryText(summary) {
  if (!summary) return ''
  const parts = [`共 ${summary.total ?? 0} 条`, `已过期 ${summary.expired ?? 0}`, `即将到期 ${summary.upcoming ?? 0}`]
  let text = parts.join(' · ')
  if ((summary.withoutOwner ?? 0) > 0) text += ` · 未指定责任人 ${summary.withoutOwner}`
  return text
}

/** 按责任人分组的展示行：owner 缺省时归到「未指定责任人」。 */
export function reminderOwnerGroups(payload) {
  const groups = Array.isArray(payload?.byOwner) ? payload.byOwner : []
  return groups.map((group) => ({
    owner: group.owner || '',
    displayName: group.owner || '未指定责任人',
    sourceLabel: ownerSourceLabel(group.ownerSource),
    total: group.total ?? 0,
    expired: group.expired ?? 0,
    upcoming: group.upcoming ?? 0,
    ruleIds: Array.isArray(group.ruleIds) ? group.ruleIds : []
  }))
}
