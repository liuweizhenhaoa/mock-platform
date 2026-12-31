import { describe, expect, it } from 'vitest'
import {
  candidateRows,
  missCandidatesFromBody,
  missHintText,
  nearestRows,
  normalizeTraceId,
  outcomeMeta,
  traceConditionLabel,
  traceFallbackText,
  traceHeadline
} from './requestTrace'

describe('命中追踪（R28）', () => {
  it('normalizeTraceId 校验空值与长度上限', () => {
    expect(normalizeTraceId('').error).toContain('请输入追踪号')
    expect(normalizeTraceId('   ').error).toContain('请输入追踪号')
    expect(normalizeTraceId(null).error).toContain('请输入追踪号')
    expect(normalizeTraceId('x'.repeat(129)).error).toContain('最长 128')
    expect(normalizeTraceId('  tr-abc  ')).toEqual({ traceId: 'tr-abc' })
    expect(normalizeTraceId('x'.repeat(128)).traceId).toHaveLength(128)
  })

  it('candidateRows 归一未命中候选与完整候选并按需回退 failedCount', () => {
    const compact = candidateRows([{
      ruleId: 5, ruleName: '按页查询订单', failedCount: 2,
      failedConditions: [{ type: 'QUERY', key: 'page', message: '查询参数 page 不匹配', expected: '1', actual: '2' }]
    }])
    expect(compact[0].label).toBe('#5 按页查询订单')
    expect(compact[0].matched).toBe(false)
    expect(compact[0].failedCount).toBe(2)
    expect(compact[0].firstFailure).toBe('查询参数 page 不匹配')
    expect(compact[0].failures[0].typeLabel).toBe('查询参数')
    expect(compact[0].failures[0].key).toBe('page')

    const full = candidateRows([{ ruleId: 9, matched: true, failedConditions: [] }, { ruleId: 10 }])
    expect(full[0].matched).toBe(true)
    expect(full[0].failedCount).toBe(0)
    expect(full[1].ruleName).toBe('规则 #10')
  })

  it('missCandidatesFromBody 与 missHintText 读取未命中响应体', () => {
    expect(missCandidatesFromBody(null)).toEqual([])
    expect(missCandidatesFromBody({ candidates: 'bad' })).toEqual([])
    const rows = missCandidatesFromBody({
      matched: false,
      hint: '未命中任何规则。最接近的是 #5「x」',
      candidates: [{ ruleId: 5, ruleName: 'x', failedCount: 1, firstFailure: '缺少请求头 X-Tenant' }]
    })
    expect(rows).toHaveLength(1)
    expect(rows[0].firstFailure).toBe('缺少请求头 X-Tenant')
    expect(missHintText({ matched: false, hint: '未命中任何规则。最接近的是 #5' }))
      .toBe('未命中任何规则。最接近的是 #5')
    expect(missHintText({ matched: false, missReason: 'NO_RULE' })).toContain('回退真实服务')
    expect(missHintText({ matched: true })).toBe('')
    expect(missHintText(null)).toBe('')
  })

  it('outcomeMeta / traceHeadline / traceFallbackText / nearestRows', () => {
    expect(outcomeMeta('HIT')).toEqual({ label: '命中规则', tone: 'ok' })
    expect(outcomeMeta('MISS')).toEqual({ label: '未命中', tone: 'danger' })
    expect(traceHeadline({ matched: true, ruleId: 3, ruleName: 'A' })).toBe('命中规则 #3「A」')
    expect(traceHeadline({ matched: false, missReason: 'NO_RULE' })).toBe('未命中任何规则（NO_RULE）')
    expect(traceHeadline({ matched: false, explanation: { title: '服务端标题' } })).toBe('服务端标题')
    expect(traceFallbackText({ fallbackToReal: true })).toContain('回退真实服务')
    expect(traceFallbackText({ fallbackToReal: false })).toBe('')
    expect(traceFallbackText(null)).toBe('')
    const nearest = nearestRows({
      explanation: { nearest: [{ ruleId: 8, ruleName: 'R8', failedCount: 1, firstFailure: '路径不匹配' }] }
    })
    expect(nearest[0].label).toBe('#8 R8')
    expect(nearest[0].firstFailure).toBe('路径不匹配')
    expect(nearestRows(null)).toEqual([])
    expect(traceConditionLabel('HEADER')).toBe('请求头')
    expect(traceConditionLabel('weird')).toBe('weird')
  })
})
