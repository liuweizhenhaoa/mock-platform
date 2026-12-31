import { describe, expect, it } from 'vitest'
import {
  MAX_HAR_ENTRIES,
  buildHarPayload,
  harReasonTitle,
  harResultActionLabel,
  harSummary,
  harWriteCount,
  parseHarText
} from './harImport'

const entry = (url) => ({
  request: { method: 'GET', url },
  response: { status: 200, content: { mimeType: 'application/json', text: '{}' } }
})

describe('HAR 流量文件导入（R27）', () => {
  it('parseHarText 校验格式、空条目与条数上限', () => {
    expect(parseHarText('').error).toContain('请粘贴 HAR JSON')
    expect(parseHarText('   ').error).toContain('请粘贴 HAR JSON')
    expect(parseHarText('not json').error).toContain('不是合法的 JSON')
    expect(parseHarText('[]').error).toContain('HAR 文件格式不合法')
    expect(parseHarText('{}').error).toContain('缺少 log 对象')
    expect(parseHarText('{"log":{}}').error).toContain('log.entries')
    expect(parseHarText('{"log":{"entries":[]}}').error).toContain('log.entries 为空')

    const tooMany = { log: { entries: Array.from({ length: MAX_HAR_ENTRIES + 1 }, (_, i) => entry(`https://a.com/${i}`)) } }
    expect(parseHarText(JSON.stringify(tooMany)).error).toContain('最多导入 200 条')

    const ok = { log: { entries: [entry('https://api.example.com/x')] } }
    const parsed = parseHarText(JSON.stringify(ok))
    expect(parsed.error).toBeUndefined()
    expect(parsed.entryCount).toBe(1)
    expect(parsed.har.log.entries).toHaveLength(1)
  })

  it('buildHarPayload 必填环境、策略白名单与非法策略回退', () => {
    const har = { log: { entries: [entry('https://a.com/x')] } }
    expect(buildHarPayload(null, har).error).toContain('缺少环境信息')
    expect(buildHarPayload(3, null).error).toContain('HAR')
    const built = buildHarPayload(3, har, 'overwrite')
    expect(built.error).toBeUndefined()
    expect(built.payload).toEqual({ environmentId: 3, har, conflictStrategy: 'overwrite' })
    expect(buildHarPayload(3, har, 'merge').payload.conflictStrategy).toBe('skip')
    expect(buildHarPayload(3, har, undefined).payload.conflictStrategy).toBe('skip')
  })

  it('摘要与条数文案', () => {
    expect(harSummary({ requested: 11, creates: 2, updates: 0, skipped: 9 }))
      .toBe('扫描 11 条 · 新建 2 条 · 覆盖 0 条 · 跳过 9 条')
    expect(harSummary(null)).toBe('扫描 0 条 · 新建 0 条 · 覆盖 0 条 · 跳过 0 条')
    expect(harWriteCount({ stats: { creates: 2, updates: 1 } })).toBe(3)
    expect(harWriteCount({})).toBe(0)
  })

  it('原因码与结果动作文案有中文解释，未知码回退原文', () => {
    expect(harReasonTitle('RESPONSE_BINARY')).toContain('二进制')
    expect(harReasonTitle('EXISTING_COMPLEX')).toContain('禁止覆盖')
    expect(harReasonTitle('WHATEVER')).toBe('WHATEVER')
    expect(harReasonTitle('')).toBe('已跳过')
    expect(harResultActionLabel('created')).toBe('已新建')
    expect(harResultActionLabel('updated')).toBe('已覆盖')
    expect(harResultActionLabel('other')).toBe('other')
  })
})
