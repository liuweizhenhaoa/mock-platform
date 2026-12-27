import { describe, expect, it } from 'vitest'
import {
  DEFAULT_UNIFORM_BODY,
  buildPreviewPayload,
  buildSuccessCurl,
  buildSummaryItems,
  conditionRowsFromRule,
  conditionRowsPayload,
  conditionsSummary,
  defaultRuleNameForInterface,
  exactExceptionPrefix,
  exactExceptionPreview,
  faultBatchNotice,
  filterInterfaces,
  formatJsonBody,
  groupInterfacesByTag,
  interfaceUnderPrefix,
  interfacesFromOpenApiRows,
  interfacesFromRecentLogs,
  isWildcardRulePath,
  normalizePrefixInput,
  primaryActionLabel,
  responseModeSummary,
  responsePatchFromRule,
  singleRulePathError,
  step1Blocker,
  step2Blocker,
  validateConditionRows,
  validateResponseBodyJson
} from './batchMock.js'

describe('batchMock prefix normalization', () => {
  it('normalizes slashes and wildcard suffixes into a literal prefix + /**', () => {
    const result = normalizePrefixInput('  api/pay// ')
    expect(result.ok).toBe(true)
    expect(result.normalized).toBe('/api/pay')
    expect(result.wildcard).toBe('/api/pay/**')
    expect(result.changed).toBe(true)
    expect(result.warning).toBe('')
  })

  it('strips trailing /** /* ** and flags changed input', () => {
    for (const raw of ['/api/pay/**', '/api/pay/*', '/api/pay**', '//api//pay//']) {
      const result = normalizePrefixInput(raw)
      expect(result.ok).toBe(true)
      expect(result.normalized).toBe('/api/pay')
      expect(result.wildcard).toBe('/api/pay/**')
      expect(result.changed).toBe(true)
    }
  })

  it('refuses root catch-alls with rewrite suggestions', () => {
    for (const raw of ['/', '/**', '/*', '/{id}', '**', '/*/*']) {
      const result = normalizePrefixInput(raw)
      expect(result.ok).toBe(false)
      expect(result.error).toContain('不支持根级通配')
      expect(result.error).toContain('吞掉整站所有接口')
      expect(result.suggestions).toEqual(['改为 /api/**', '改为 /api/pay/**'])
      expect(result.hint).toContain('从文档导入')
    }
  })

  it('warns on single-segment prefixes without blocking', () => {
    const result = normalizePrefixInput('/api')
    expect(result.ok).toBe(true)
    expect(result.warning).toContain('比较宽')
  })

  it('rejects query/hash, whitespace, placeholders, illegal chars and overlong prefixes', () => {
    expect(normalizePrefixInput('/api?x=1').error).toContain('查询参数')
    expect(normalizePrefixInput('/api#x').error).toContain('片段')
    expect(normalizePrefixInput('/api pay').error).toContain('空白')
    expect(normalizePrefixInput('/api/{id}').error).toContain('字面路径段')
    expect(normalizePrefixInput('/api/a*b').error).toContain('字面路径段')
    expect(normalizePrefixInput('/api/<x>').error).toContain('非法字符')
    expect(normalizePrefixInput(`/api/${'a'.repeat(210)}`).error).toContain('不能超过 200')
  })

  it('blocks empty prefixes', () => {
    expect(normalizePrefixInput('   ').ok).toBe(false)
  })
})

describe('batchMock single path and wildcard helpers', () => {
  it('flags wildcard rules and refuses root catch-alls in the single editor', () => {
    expect(isWildcardRulePath('/api/pay/**')).toBe(true)
    expect(isWildcardRulePath('/api/pay/{id}')).toBe(true)
    expect(isWildcardRulePath('/api/pay')).toBe(false)
    expect(singleRulePathError('/**')).toContain('不支持根级通配')
    expect(singleRulePathError('/')).toContain('不支持根级通配')
    expect(singleRulePathError('/api/pay')).toBe('')
  })

  it('prefills exact exception paths inside wildcard prefixes', () => {
    expect(exactExceptionPrefix('/api/pay/**')).toBe('/api/pay/')
    expect(exactExceptionPrefix('/api/users/*')).toBe('/api/users/')
    expect(exactExceptionPreview('/api/pay/**', '/api/pay/settlements'))
      .toBe('原命中 /api/pay/** → 保存后命中 /api/pay/settlements')
  })
})

describe('batchMock unified conditions', () => {
  it('accepts Header/Query/Body rows and builds MatchCondition payloads', () => {
    const rows = [
      { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'v1' },
      { source: 'QUERY', field: 'tenant', operator: 'exists', value: '' },
      { source: 'BODY', field: '$.order.amount', operator: 'equals', value: '100' }
    ]
    expect(validateConditionRows(rows)).toEqual({ ok: true, errors: [], message: '' })
    expect(conditionRowsPayload(rows)).toEqual([
      { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'v1' },
      { source: 'QUERY', field: 'tenant', operator: 'exists', value: null },
      { source: 'BODY', field: '$.order.amount', operator: 'equals', value: 100 }
    ])
    expect(conditionsSummary(rows)).toContain('Header X-Mock-Case = v1')
  })

  it('rejects missing key/value, duplicate keys, unsupported sources and bad JSONPath', () => {
    expect(validateConditionRows([{ source: 'HEADER', field: '', operator: 'equals', value: 'v' }]).message)
      .toContain('缺少 key')
    expect(validateConditionRows([{ source: 'HEADER', field: 'X-A', operator: 'equals', value: '' }]).message)
      .toContain('缺少 value')
    expect(validateConditionRows([
      { source: 'HEADER', field: 'X-A', operator: 'equals', value: '1' },
      { source: 'HEADER', field: 'x-a', operator: 'equals', value: '2' }
    ]).message).toContain('key 重复')
    expect(validateConditionRows([{ source: 'IP', field: '1.2.3.4', operator: 'equals', value: 'x' }]).message)
      .toContain('需后端支持')
    expect(validateConditionRows([{ source: 'BODY', field: 'order.amount', operator: 'equals', value: '1' }]).message)
      .toContain('JSONPath')
    expect(validateConditionRows([{ source: 'BODY', field: '$.order', operator: 'equals', value: '{bad' }]).message)
      .toContain('合法 JSON')
    expect(validateConditionRows([{ source: 'HEADER', field: 'X-A', operator: 'regex', value: '[' }]).message)
      .toContain('正则')
  })

  it('parses stored rule conditions (JSON string or array) back into rows', () => {
    const fromString = conditionRowsFromRule({
      matchConditions: JSON.stringify([{ source: 'HEADER', field: 'X-A', operator: 'equals', value: '1' }])
    })
    expect(fromString).toHaveLength(1)
    expect(fromString[0].field).toBe('X-A')
    expect(conditionRowsFromRule({ matchConditions: null })).toEqual([])
  })
})

describe('batchMock response validation and strategies', () => {
  it('validates and formats JSON bodies', () => {
    expect(validateResponseBodyJson(DEFAULT_UNIFORM_BODY)).toBe('')
    expect(validateResponseBodyJson('{bad')).toContain('不是合法的 JSON')
    expect(validateResponseBodyJson('   ')).toContain('不能为空')
    const formatted = formatJsonBody('{"a":1}')
    expect(formatted.ok).toBe(true)
    expect(formatted.text).toContain('\n')
  })

  it('builds a prefix preview payload (1 wildcard rule, default ANY, permanent)', () => {
    const payload = buildPreviewPayload({
      environmentId: 7,
      method: 'ANY',
      rangeType: 'prefix',
      normalizedPrefix: '/api/pay',
      conditionRows: [{ source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'v1' }],
      strategy: 'uniform',
      uniformStatusCode: 200,
      uniformBody: DEFAULT_UNIFORM_BODY,
      priority: 0,
      enabled: true,
      expiryMode: 'permanent'
    })
    expect(payload.environmentId).toBe(7)
    expect(payload.method).toBe('ANY')
    expect(payload.range).toEqual({ type: 'prefix', pathPrefix: '/api/pay' })
    expect(payload.conditions).toHaveLength(1)
    expect(payload.response.statusCode).toBe(200)
    expect(payload.response.contentType).toBe('application/json')
    expect(payload.response.responseBody).toBe(DEFAULT_UNIFORM_BODY)
    expect(payload.enabled).toBe(true)
    expect(payload.permanent).toBe(true)
    expect(payload.expiresAt).toBeNull()
  })

  it('builds interface preview payloads for uniform, openapi and recorded strategies', () => {
    const openapiItem = interfacesFromOpenApiRows([{
      method: 'GET',
      path: '/api/orders/{id}',
      name: '查询订单',
      status: 'new',
      rule: {
        name: '查询订单',
        statusCode: 201,
        contentType: 'application/json',
        responseBody: '{"orderId":42}'
      }
    }])[0]
    expect(openapiItem.hasDocumentResponse).toBe(true)
    const uniform = buildPreviewPayload({
      environmentId: 1,
      method: 'GET',
      rangeType: 'interfaces',
      selectedInterfaces: [openapiItem],
      strategy: 'uniform',
      uniformBody: DEFAULT_UNIFORM_BODY,
      conditionRows: [],
      enabled: false
    })
    expect(uniform.range.type).toBe('interfaces')
    expect(uniform.range.interfaces[0]).toEqual({
      method: 'GET', path: '/api/orders/{id}', name: '查询订单 Mock', targetHost: null
    })
    expect(uniform.enabled).toBe(false)

    const openapi = buildPreviewPayload({
      environmentId: 1,
      method: 'GET',
      rangeType: 'interfaces',
      selectedInterfaces: [openapiItem],
      strategy: 'openapi',
      conditionRows: []
    })
    expect(openapi.range.interfaces[0].responseBody).toBe('{"orderId":42}')
    expect(openapi.range.interfaces[0].statusCode).toBe(201)

    const recordedItem = interfacesFromRecentLogs([{
      httpMethod: 'POST',
      requestPath: '/api/refund',
      createdAt: new Date().toISOString(),
      responseSummary: '{"ok":true}'
    }], { now: Date.now() })[0]
    expect(recordedItem.source).toBe('recorded')
    const recorded = buildPreviewPayload({
      environmentId: 1,
      method: 'POST',
      rangeType: 'interfaces',
      selectedInterfaces: [recordedItem],
      strategy: 'recorded',
      conditionRows: []
    })
    expect(recorded.range.interfaces[0].responseBody).toBe('{"ok":true}')
  })
})

describe('batchMock interface sources', () => {
  it('dedupes by method+path and groups by tag with selected counts', () => {
    const items = interfacesFromOpenApiRows([
      { method: 'get', path: '/api/orders/{id}', name: '订单', status: 'new' },
      { method: 'GET', path: '/api/orders/{id}', name: '重复', status: 'new' },
      { method: 'POST', path: '/api/pay', name: '支付', status: 'new' },
      { method: 'GET', path: '/bad', status: 'unsupported' }
    ])
    expect(items).toHaveLength(3)
    expect(items.find((item) => item.path === '/bad').disabled).toBe(true)
    const groups = groupInterfacesByTag(items, new Set([items[0].key]))
    const apiGroup = groups.find((group) => group.tag === 'api')
    expect(apiGroup.selectedCount).toBe(1)
    expect(filterInterfaces(items, '支付')).toHaveLength(1)
    expect(filterInterfaces(items, 'orders')[0].name).toBe('订单')
  })

  it('filters recent logs to the last 24h and dedupes repeated calls', () => {
    const now = Date.now()
    const logs = [
      { httpMethod: 'GET', requestPath: '/api/orders/1', createdAt: new Date(now - 1000).toISOString(), responseSummary: '{"ok":true}' },
      { httpMethod: 'GET', requestPath: '/api/orders/1?x=1', createdAt: new Date(now - 2000).toISOString() },
      { httpMethod: 'POST', requestPath: '/api/old', createdAt: new Date(now - 25 * 3600 * 1000).toISOString() },
      { httpMethod: 'POST', requestPath: '/api/refund', createdAt: new Date(now - 3000).toISOString(), responseSummary: 'ok summary' }
    ]
    const items = interfacesFromRecentLogs(logs, { now })
    expect(items).toHaveLength(2)
    expect(items.map((item) => item.path)).toEqual(['/api/orders/1', '/api/refund'])
    expect(items[0].responseBody).toBe('{"ok":true}')
    expect(items[1].responseBody).toContain('recordedSummary')
    expect(defaultRuleNameForInterface(items[0])).toBe('1 Mock')
  })
})

describe('batchMock wizard gates, summaries and curl', () => {
  it('blocks step 1 on production, missing environment and root catch-all', () => {
    expect(step1Blocker({ isProduction: true, environmentId: 1, rangeType: 'prefix', prefixResult: { ok: true } }))
      .toContain('生产环境禁止 Mock')
    expect(step1Blocker({ environmentId: null, rangeType: 'prefix', prefixResult: { ok: true } }))
      .toContain('请选择目标环境')
    expect(step1Blocker({ environmentId: 1, rangeType: 'prefix', prefixResult: normalizePrefixInput('/**') }))
      .toContain('不支持根级通配')
    expect(step1Blocker({ environmentId: 1, rangeType: 'interfaces', selectedInterfaces: [] }))
      .toContain('至少勾选 1 个接口')
    expect(step1Blocker({
      environmentId: 1,
      rangeType: 'prefix',
      prefixResult: normalizePrefixInput('/api/pay')
    })).toBe('')
  })

  it('blocks step 2 on invalid conditions, invalid JSON and mismatched response strategies', () => {
    expect(step2Blocker({
      rangeType: 'prefix',
      strategy: 'uniform',
      uniformBody: '{bad',
      conditionRows: []
    })).toContain('不是合法的 JSON')
    expect(step2Blocker({
      rangeType: 'prefix',
      strategy: 'uniform',
      uniformBody: DEFAULT_UNIFORM_BODY,
      conditionRows: [{ source: 'IP', field: 'x', operator: 'equals', value: '1' }]
    })).toContain('需后端支持')
    expect(step2Blocker({
      rangeType: 'prefix',
      strategy: 'openapi',
      uniformBody: DEFAULT_UNIFORM_BODY,
      conditionRows: []
    })).toContain('选接口清单')
    expect(step2Blocker({
      rangeType: 'interfaces',
      strategy: 'recorded',
      selectedInterfaces: [{ source: 'openapi' }],
      uniformBody: DEFAULT_UNIFORM_BODY,
      conditionRows: []
    })).toContain('最近请求录制')
    expect(step2Blocker({
      rangeType: 'interfaces',
      strategy: 'openapi',
      selectedInterfaces: [{ source: 'openapi' }],
      uniformBody: DEFAULT_UNIFORM_BODY,
      conditionRows: []
    })).toBe('')
  })

  it('builds the 9 summary items and action labels', () => {
    const items = buildSummaryItems({
      environmentLabel: 'dev (dev)',
      rangeType: 'prefix',
      normalizedPrefix: '/api/pay',
      prefixResult: normalizePrefixInput('/api/pay/**'),
      method: 'ANY',
      conditionRows: [],
      strategy: 'uniform',
      expiryMode: 'permanent',
      ruleName: '',
      enabled: true
    }, { count: 1 })
    expect(items).toHaveLength(9)
    expect(items.map((item) => item.label)).toEqual([
      '环境', '路径前缀', '方法', '匹配条件', '响应策略', '响应方式', '生效期', '规则名称', '预计生成条数'
    ])
    // 不选就是正常返回：确认页必须能把这一点说清楚，否则没人敢批。
    expect(items[5].value).toBe('正常返回')
    expect(items[1].value).toContain('/api/pay/**')
    expect(items[1].badge).toBe('通配')
    expect(items[7].value).toBe('/api/pay 前缀 Mock')
    expect(items[8].badge).toBe('启用')
    expect(primaryActionLabel(3, true)).toBe('生成并启用 3 条规则')
    expect(primaryActionLabel(3, false)).toBe('生成并保存为草稿（3 条）')
  })

  it('states the 响应方式 the batch will actually write', () => {
    expect(responseModeSummary({})).toBe('正常返回')
    expect(responseModeSummary({ delayMs: 2500 })).toBe('慢 2500 ms 后正常返回')
    expect(responseModeSummary({ faultInjection: { mode: 'reset' } })).toBe('断连（立即中断连接，无完整响应）')
    expect(responseModeSummary({ faultInjection: { mode: 'timeout', holdMs: 8000 } }))
      .toBe('超时（挂起 8000 ms 后中断连接）')
    // 超时挂起时长缺失时按默认 15s 说，而不是显示 undefined。
    expect(responseModeSummary({ faultInjection: { mode: 'timeout' } })).toContain('15000 ms')
  })

  it('carries the 响应方式 into the preview payload and blocks an illegal one', () => {
    const payload = buildPreviewPayload({
      environmentId: 1,
      method: 'ANY',
      rangeType: 'prefix',
      normalizedPrefix: '/api/pay',
      prefixResult: normalizePrefixInput('/api/pay'),
      strategy: 'uniform',
      conditionRows: [],
      uniformBody: DEFAULT_UNIFORM_BODY,
      delayMs: 0,
      faultInjection: { mode: 'timeout', holdMs: 8000 }
    })
    expect(payload.response.faultInjection).toEqual({ mode: 'timeout', holdMs: 8000 })
    expect(payload.response.delayMs).toBe(0)
    // 不选就不下发：服务端读到缺省会保留每条规则原有的故障配置。
    expect(buildPreviewPayload({ environmentId: 1, rangeType: 'prefix', conditionRows: [] }).response.faultInjection)
      .toBeNull()

    const base = { isProduction: false, conditionRows: [], uniformBody: DEFAULT_UNIFORM_BODY }
    expect(step2Blocker(base)).toBe('')
    expect(step2Blocker({ ...base, faultInjection: { mode: 'timeout', holdMs: 500 } }))
      .toContain('1000-60000')
    expect(step2Blocker({ ...base, faultInjection: { mode: 'explode' } }))
      .toContain('故障注入')
    expect(step2Blocker({ ...base, delayMs: 90000 })).toContain('0-60000')
  })

  it('builds a success curl with X-Mock-Env and condition headers/query', () => {
    const curl = buildSuccessCurl({
      method: 'POST',
      url: 'http://localhost:8081/mock/DEMO/api/pay/example',
      envCode: 'dev',
      conditions: [
        { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'v1' },
        { source: 'QUERY', field: 'tenant', operator: 'equals', value: 't1' }
      ]
    })
    expect(curl).toContain("curl -X POST 'http://localhost:8081/mock/DEMO/api/pay/example?tenant=t1'")
    expect(curl).toContain("-H 'X-Mock-Env: dev'")
    expect(curl).toContain("-H 'X-Mock-Case: v1'")
  })
})

describe('fault batch notice keeps the wizard honest about 中招范围', () => {
  const prefix = normalizePrefixInput('/api/pay')

  it('stays silent unless 超时/断连 is selected', () => {
    expect(faultBatchNotice({ responsePreset: 'normal', rangeType: 'interfaces', selectedInterfaces: [{ path: '/a' }] })).toBeNull()
    expect(faultBatchNotice({ responsePreset: 'slow', rangeType: 'prefix', prefixResult: prefix })).toBeNull()
    expect(faultBatchNotice({ rangeType: 'interfaces' })).toBeNull()
  })

  it('counts the checked interfaces live', () => {
    const selected = [{ path: '/api/a' }, { path: '/api/b' }, { path: '/api/c' }]
    const notice = faultBatchNotice({ responsePreset: 'reset', rangeType: 'interfaces', selectedInterfaces: selected })
    expect(notice.count).toBe(3)
    expect(notice.title).toBe('本批 3 条都会中招（断连）')
    expect(notice.description).toContain('只有命中这些规则的请求收不到响应体')

    const timeout = faultBatchNotice({ responsePreset: 'timeout', rangeType: 'interfaces', selectedInterfaces: selected })
    expect(timeout.title).toContain('超时')

    const empty = faultBatchNotice({ responsePreset: 'reset', rangeType: 'interfaces', selectedInterfaces: [] })
    expect(empty.count).toBe(0)
    expect(empty.title).toContain('勾选接口后')
  })

  it('counts prefix matches across the loaded interface lists, deduped', () => {
    const candidates = [
      { method: 'GET', path: '/api/pay/refund' },
      { method: 'GET', path: '/api/pay/refund' },
      { method: 'POST', path: '/api/pay/query' },
      { method: 'GET', path: '/api/pay' },
      { method: 'GET', path: '/api/orders' },
      { method: 'ANY', path: '/api/pay/channels' }
    ]
    const notice = faultBatchNotice({ responsePreset: 'timeout', rangeType: 'prefix', prefixResult: prefix, candidateItems: candidates })
    expect(notice.basis).toBe('matched')
    expect(notice.count).toBe(4)
    expect(notice.title).toContain('已识别 4 个接口')
    expect(notice.title).toContain('本批都会中招（超时）')
    expect(notice.description).toContain('一并中招')
  })

  it('falls back to the wildcard wording when no loaded list covers the prefix', () => {
    const notice = faultBatchNotice({
      responsePreset: 'reset',
      rangeType: 'prefix',
      prefixResult: prefix,
      candidateItems: [{ method: 'GET', path: '/api/orders' }]
    })
    expect(notice.basis).toBe('wildcard')
    expect(notice.count).toBe(1)
    expect(notice.title).toContain('1 条通配规则')
    expect(notice.description).toContain('其他路径不受影响')
  })

  it('asks to fix an invalid prefix before promising any count', () => {
    const notice = faultBatchNotice({
      responsePreset: 'reset',
      rangeType: 'prefix',
      prefixResult: { ok: false, error: '请填写路径前缀', normalized: '' },
      candidateItems: []
    })
    expect(notice.basis).toBe('invalid')
    expect(notice.count).toBe(0)
    expect(notice.description).toBe('请填写路径前缀')
  })
})

describe('interfaceUnderPrefix matches real hierarchy only', () => {
  it('accepts the prefix itself and its children', () => {
    expect(interfaceUnderPrefix('/api/pay', '/api/pay')).toBe(true)
    expect(interfaceUnderPrefix('/api/pay/refund', '/api/pay')).toBe(true)
    expect(interfaceUnderPrefix('/api/pay/a/b', '/api/pay')).toBe(true)
  })

  it('rejects lookalike segments and empty inputs', () => {
    expect(interfaceUnderPrefix('/api/payment', '/api/pay')).toBe(false)
    expect(interfaceUnderPrefix('/api', '/api/pay')).toBe(false)
    expect(interfaceUnderPrefix('', '/api/pay')).toBe(false)
    expect(interfaceUnderPrefix('/api/pay/x', '')).toBe(false)
    expect(interfaceUnderPrefix('/api/pay/x', '/api/pay/')).toBe(true)
  })
})

describe('response reuse patch from stored rules (模板复用)', () => {
  it('maps normal / slow / timeout / reset back into the uniform response form', () => {
    expect(responsePatchFromRule({ statusCode: 200, responseBody: '{"a":1}', delayMs: 0 }))
      .toMatchObject({ statusCode: 200, body: '{"a":1}', preset: 'normal', seconds: null, holdMs: null })
    expect(responsePatchFromRule({ statusCode: 201, responseBody: '{}', delayMs: 3500 }))
      .toMatchObject({ statusCode: 201, preset: 'slow', seconds: 3.5 })
    expect(responsePatchFromRule({ statusCode: 200, responseBody: '{}', faultInjection: '{"mode":"timeout","holdMs":9000}' }))
      .toMatchObject({ preset: 'timeout', holdMs: 9000 })
    expect(responsePatchFromRule({ statusCode: 200, responseBody: '{}', faultInjection: { mode: 'reset' } }))
      .toMatchObject({ preset: 'reset' })
  })

  it('falls back to the default hold and keeps faults ahead of delays', () => {
    expect(responsePatchFromRule(
      { statusCode: 200, delayMs: 5000, faultInjection: '{"mode":"timeout"}' },
      { defaultHoldMs: 15000 }
    )).toMatchObject({ preset: 'timeout', holdMs: 15000 })
  })

  it('flags rules carrying a response sequence so the wizard can say it will not be reused', () => {
    expect(responsePatchFromRule({ statusCode: 200, responseSequence: JSON.stringify({ mode: 'loop', steps: [{}, {}] }) }))
      .toMatchObject({ preset: 'normal', hasSequence: true })
    expect(responsePatchFromRule({ statusCode: 200, responseSequence: null })).toMatchObject({ hasSequence: false })
  })

  it('tolerates blank or broken serialized fields', () => {
    expect(responsePatchFromRule({})).toMatchObject({ statusCode: null, body: '', preset: 'normal', hasSequence: false })
    expect(responsePatchFromRule({ faultInjection: '坏JSON', delayMs: 'x' })).toMatchObject({ preset: 'normal' })
  })
})
