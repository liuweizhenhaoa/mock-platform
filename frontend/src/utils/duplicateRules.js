/**
 * 重复规则检测（R33）纯函数：把 /http-rules/duplicates 的结果翻译成徽标、标题与文案。
 * 三类问题：
 *   IDENTICAL     条件完全相同，后一条永远不会被选中
 *   SHADOWED      被更宽且优先级更高的规则遮蔽
 *   SAME_RESPONSE 条件不同但响应配置完全相同
 */
export const DUPLICATE_TYPE_META = Object.freeze({
  IDENTICAL: {
    label: '完全重复',
    tone: 'warn',
    summary: '匹配条件完全相同，排在后面的规则不会被命中'
  },
  SHADOWED: {
    label: '被遮蔽',
    tone: 'warn',
    summary: '更宽且优先级更高的规则先匹配，条件更严的规则永远不会被命中'
  },
  SAME_RESPONSE: {
    label: '响应相同',
    tone: 'info',
    summary: '条件不同但响应配置完全一样，确认是否漏改响应'
  }
})

const LEVEL_LABEL = { warn: '需处理', info: '可优化', error: '需处理' }

export function duplicateTypeMeta(type) {
  return DUPLICATE_TYPE_META[type] || { label: type || '未知', tone: 'neutral', summary: '' }
}

export function duplicateLevelLabel(level) {
  return LEVEL_LABEL[level] || '提示'
}

export function duplicateRuleLabel(rule) {
  if (!rule) return ''
  return `#${rule.ruleId} ${rule.ruleName || ''}`.trim()
}

export function duplicateGroupTitle(group) {
  if (!group) return ''
  const target = group.targetHost ? ` · 目标 ${group.targetHost}` : ''
  return `${group.method || 'GET'} ${group.path || ''}${target}`
}

export function duplicateGroupCount(group) {
  return Array.isArray(group?.findings) ? group.findings.length : 0
}

/** 汇总徽标：没有问题时 ok，有问题时 warn。 */
export function duplicateBadge(summary) {
  const total = Number(summary?.findings) || 0
  if (!summary || total === 0) {
    return { tone: 'ok', label: '未发现重复或遮蔽' }
  }
  return { tone: 'warn', label: `发现 ${total} 处可优化` }
}

/** 一句话汇总：规则数、分组数与三类问题计数（只列非零项）。 */
export function duplicateSummaryText(summary) {
  if (!summary) return ''
  const parts = [
    `生效规则 ${summary.active ?? 0} 条`,
    `${summary.groups ?? 0} 组同接口规则待确认`
  ]
  if (summary.identical) parts.push(`完全重复 ${summary.identical}`)
  if (summary.shadowed) parts.push(`被遮蔽 ${summary.shadowed}`)
  if (summary.sameResponse) parts.push(`响应相同 ${summary.sameResponse}`)
  if (summary.inactive) parts.push(`停用 / 过期 ${summary.inactive} 条未参与`)
  return parts.join(' · ')
}

/** 每条发现的一句话标题：谁遮蔽了谁。 */
export function duplicateFindingHeadline(finding) {
  if (!finding) return ''
  const meta = duplicateTypeMeta(finding.type)
  return `${meta.label}：${duplicateRuleLabel(finding.winner)} → ${duplicateRuleLabel(finding.target)}`
}

/** 按类型统计当前结果（用于顶部计数芯片）。 */
export function duplicateTypeCounts(payload) {
  const counts = { IDENTICAL: 0, SHADOWED: 0, SAME_RESPONSE: 0 }
  for (const group of payload?.groups || []) {
    for (const finding of group.findings || []) {
      if (finding.type in counts) counts[finding.type] += 1
    }
  }
  return counts
}
