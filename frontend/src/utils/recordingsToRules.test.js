import { describe, expect, it } from 'vitest'
import {
  MAX_BATCH_CONVERSION,
  MASKING_KIND_LABELS,
  REASON_TITLES,
  STRATEGY_OPTIONS,
  actionLabel,
  buildToRulesPayload,
  conversionSummary,
  isValidIdempotencyKey,
  maskedKindsText,
  maskingKindLabel,
  newIdempotencyKey,
  reasonTitle,
  selectorFromHours,
  summarizeMaskings
} from './recordingsToRules'

describe('buildToRulesPayload', () => {
  it('勾选模式产出去重后的 recordingIds', () => {
    const { payload, error } = buildToRulesPayload({
      mode: 'ids',
      ids: [7, 7, 3, Number('9')],
      strategy: 'skip'
    }, 42)
    expect(error).toBeUndefined()
    expect(payload).toEqual({ environmentId: 42, conflictStrategy: 'skip', recordingIds: [7, 3, 9] })
  })

  it('勾选模式空选或超限直接报本地错误，不发请求', () => {
    expect(buildToRulesPayload({ mode: 'ids', ids: [] }, 1).error).toContain('请先勾选')
    const tooMany = Array.from({ length: MAX_BATCH_CONVERSION + 1 }, (_, i) => i + 1)
    expect(buildToRulesPayload({ mode: 'ids', ids: tooMany }, 1).error).toContain('最多转换 200 条')
  })

  it('selector 模式只在有真实条件时放行，limit 截到上限', () => {
    const { payload } = buildToRulesPayload({
      mode: 'selector',
      strategy: 'overwrite',
      selector: { path: ' /orders ', method: 'post', hours: 24, limit: 999 }
    }, 42)
    expect(payload.environmentId).toBe(42)
    expect(payload.conflictStrategy).toBe('overwrite')
    expect(payload.selector.path).toBe('/orders')
    expect(payload.selector.method).toBe('POST')
    expect(payload.selector.limit).toBe(MAX_BATCH_CONVERSION)
    expect(Date.parse(payload.selector.from)).toBeLessThan(Date.now())
    expect(payload.recordingIds).toBeUndefined()
  })

  it('selector 空条件与非法策略分别处理', () => {
    const empty = buildToRulesPayload({ mode: 'selector', selector: {} }, 1)
    expect(empty.error).toContain('至少一个条件')
    const fallback = buildToRulesPayload({ mode: 'ids', ids: [1], strategy: 'merge' }, 1)
    expect(fallback.payload.conflictStrategy).toBe('skip')
  })

  it('缺环境直接失败', () => {
    expect(buildToRulesPayload({ mode: 'ids', ids: [1] }, null).error).toContain('缺少环境')
  })
})

describe('文案与聚合', () => {
  it('脱敏种类聚合保持首次顺序并累计次数', () => {
    const rows = summarizeMaskings([
      { kind: 'phone', count: 1, where: 'path' },
      { kind: 'phone', count: 2, where: 'body' },
      { kind: 'key', count: 1, where: 'body' }
    ])
    expect(rows).toEqual([
      { kind: 'phone', label: '手机号', count: 3 },
      { kind: 'key', label: '敏感字段', count: 1 }
    ])
    expect(summarizeMaskings(null)).toEqual([])
  })

  it('maskedKindsText 覆盖空与常规', () => {
    expect(maskedKindsText({})).toBe('无需脱敏')
    expect(maskedKindsText({ phone: 2, idcard: 1 })).toBe('手机号×2 身份证号×1')
  })

  it('后端每个 kind / reasonCode 都有中文文案', () => {
    for (const kind of ['phone', 'idcard', 'card', 'email', 'jwt', 'token', 'key']) {
      expect(MASKING_KIND_LABELS[kind]).toBeTruthy()
      expect(maskingKindLabel(kind)).toBe(MASKING_KIND_LABELS[kind])
    }
    for (const code of ['NOT_AVAILABLE', 'BATCH_DUPLICATE', 'RESPONSE_SKIPPED', 'RESPONSE_BINARY',
      'INVALID_PATH', 'EXISTING_RULE', 'EXISTING_COMPLEX', 'CANDIDATE_INVALID']) {
      expect(REASON_TITLES[code]).toBeTruthy()
    }
    expect(reasonTitle('FUTURE_CODE')).toBe('FUTURE_CODE')
    expect(actionLabel('create-duplicate')).toBe('新建副本')
    expect(actionLabel('update')).toBe('覆盖响应')
  })

  it('策略选项与后端 STRATEGIES 对齐且默认 skip', () => {
    expect(STRATEGY_OPTIONS.map((o) => o.value)).toEqual(['skip', 'overwrite', 'duplicate'])
  })

  it('selectorFromHours 只接受正数小时', () => {
    expect(selectorFromHours(0)).toBeNull()
    expect(selectorFromHours('abc')).toBeNull()
    expect(selectorFromHours(3)).toMatch(/Z$/)
  })

  it('conversionSummary 以实际写入结果为准', () => {
    const text = conversionSummary({
      stats: { creates: 2, updates: 1, skipped: 3, maskedKinds: { phone: 2 } },
      results: [{ action: 'created' }, { action: 'updated' }],
      skipped: [{}, {}, {}]
    })
    expect(text).toBe('新建 1 条 · 覆盖 1 条 · 跳过 3 条 · 手机号×2')
    expect(conversionSummary({})).toContain('新建 0 条')
  })
})

describe('幂等键（R25）', () => {
  it('newIdempotencyKey 生成合法且互不相同的键', () => {
    const a = newIdempotencyKey()
    const b = newIdempotencyKey()
    expect(a).not.toBe(b)
    expect(isValidIdempotencyKey(a)).toBe(true)
    expect(isValidIdempotencyKey(b)).toBe(true)
    expect(a.length).toBeLessThanOrEqual(128)
  })

  it('isValidIdempotencyKey 校验字符集与长度', () => {
    expect(isValidIdempotencyKey('key-1:a_b.c')).toBe(true)
    expect(isValidIdempotencyKey('bad key')).toBe(false)
    expect(isValidIdempotencyKey('')).toBe(false)
    expect(isValidIdempotencyKey('a'.repeat(129))).toBe(false)
    expect(isValidIdempotencyKey(null)).toBe(false)
  })

  it('buildToRulesPayload 透传幂等键，缺省不带；非法键本地拦截', () => {
    const withKey = buildToRulesPayload({ mode: 'ids', ids: [1], idempotencyKey: ' r2r-abc ' }, 7)
    expect(withKey.payload.idempotencyKey).toBe('r2r-abc')
    const without = buildToRulesPayload({ mode: 'ids', ids: [1] }, 7)
    expect(without.payload.idempotencyKey).toBeUndefined()
    const bad = buildToRulesPayload({ mode: 'ids', ids: [1], idempotencyKey: 'bad key' }, 7)
    expect(bad.error).toContain('幂等键')
  })
})
