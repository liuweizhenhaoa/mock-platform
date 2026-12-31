import { describe, expect, it } from 'vitest'
import {
  duplicateBadge,
  duplicateFindingHeadline,
  duplicateGroupCount,
  duplicateGroupTitle,
  duplicateLevelLabel,
  duplicateRuleLabel,
  duplicateSummaryText,
  duplicateTypeCounts,
  duplicateTypeMeta
} from './duplicateRules'

const payload = {
  summary: { active: 6, groups: 2, identical: 1, shadowed: 1, sameResponse: 0, inactive: 2, findings: 2 },
  groups: [
    {
      method: 'GET',
      path: '/api/pay',
      targetHost: null,
      findings: [
        { type: 'IDENTICAL', level: 'warn', winner: { ruleId: 1, ruleName: '宽规则' }, target: { ruleId: 2, ruleName: '重复规则' } }
      ]
    },
    {
      method: 'POST',
      path: '/api/order',
      targetHost: 'api.example.com',
      findings: [
        { type: 'SHADOWED', level: 'warn', winner: { ruleId: 3, ruleName: 'A' }, target: { ruleId: 4, ruleName: 'B' } },
        { type: 'SAME_RESPONSE', level: 'info', winner: { ruleId: 5, ruleName: 'C' }, target: { ruleId: 6, ruleName: 'D' } }
      ]
    }
  ]
}

describe('duplicateRules helpers', () => {
  it('maps types to labels and tones', () => {
    expect(duplicateTypeMeta('IDENTICAL')).toMatchObject({ label: '完全重复', tone: 'warn' })
    expect(duplicateTypeMeta('SHADOWED')).toMatchObject({ label: '被遮蔽', tone: 'warn' })
    expect(duplicateTypeMeta('SAME_RESPONSE')).toMatchObject({ label: '响应相同', tone: 'info' })
    expect(duplicateTypeMeta('UNKNOWN')).toMatchObject({ label: 'UNKNOWN', tone: 'neutral' })
    expect(duplicateLevelLabel('warn')).toBe('需处理')
    expect(duplicateLevelLabel('info')).toBe('可优化')
  })

  it('builds badge from finding count', () => {
    expect(duplicateBadge(payload.summary)).toMatchObject({ tone: 'warn', label: '发现 2 处可优化' })
    expect(duplicateBadge({ findings: 0 })).toMatchObject({ tone: 'ok', label: '未发现重复或遮蔽' })
    expect(duplicateBadge(null)).toMatchObject({ tone: 'ok' })
  })

  it('summarizes rule counts and non-zero categories', () => {
    const text = duplicateSummaryText(payload.summary)
    expect(text).toContain('生效规则 6 条')
    expect(text).toContain('2 组同接口规则待确认')
    expect(text).toContain('完全重复 1')
    expect(text).toContain('被遮蔽 1')
    expect(text).not.toContain('响应相同')
    expect(text).toContain('停用 / 过期 2 条未参与')
    expect(duplicateSummaryText(null)).toBe('')
  })

  it('renders group and finding headlines', () => {
    expect(duplicateGroupTitle(payload.groups[0])).toBe('GET /api/pay')
    expect(duplicateGroupTitle(payload.groups[1])).toBe('POST /api/order · 目标 api.example.com')
    expect(duplicateGroupCount(payload.groups[1])).toBe(2)
    expect(duplicateGroupCount(null)).toBe(0)
    expect(duplicateRuleLabel({ ruleId: 7, ruleName: '规则' })).toBe('#7 规则')
    expect(duplicateFindingHeadline(payload.groups[0].findings[0])).toBe('完全重复：#1 宽规则 → #2 重复规则')
  })

  it('counts findings by type', () => {
    expect(duplicateTypeCounts(payload)).toEqual({ IDENTICAL: 1, SHADOWED: 1, SAME_RESPONSE: 1 })
    expect(duplicateTypeCounts(null)).toEqual({ IDENTICAL: 0, SHADOWED: 0, SAME_RESPONSE: 0 })
  })
})
