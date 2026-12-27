import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  bodyRowsFromRule,
  businessConditions,
  caseClaimOf,
  caseDraftFromRule,
  caseImpact,
  caseKindOf,
  caseNameOf,
  conditionListOf,
  describeCase,
  endpointIssues,
  endpointUsage,
  evidenceSummary,
  exampleRequestForCase,
  filterEndpoints,
  groupByEndpoint,
  hasFaultInjection,
  headerMapOf,
  hitStatsPhase,
  indexHitStats,
  isSwitchableCase,
  MARKER_OPERATOR_LABEL,
  markerConditionOf,
  markerConditionText,
  nextCaseSelection,
  orphanTrafficNote,
  pathMatchesPattern,
  pickedCaseOf,
  recommendedPriority,
  ruleUsage,
  sequenceInfoOf,
  suggestCaseName,
  withCaseMarker,
  withoutCaseMarker
} from './endpointCases.js'

const NOW = Date.parse('2026-12-21T00:00:00Z')

function rule(overrides = {}) {
  return {
    id: 1,
    name: 'pay-default',
    path: '/api/pay',
    method: 'POST',
    statusCode: 200,
    responseBody: '{"ok":true}',
    priority: 0,
    enabled: true,
    environmentId: 7,
    matchHeaders: {},
    matchQuery: {},
    updatedAt: '2026-12-20T10:00:00Z',
    updatedBy: 'evans',
    ...overrides
  }
}

test('a Case is just a rule: the marker decides whether a person can click it', () => {
  const fallback = rule()
  const declined = rule({ id: 2, name: 'pay-declined', priority: 20, matchHeaders: { 'X-Mock-Case': 'declined' } })
  assert.equal(caseKindOf(fallback), 'fallback')
  assert.equal(caseKindOf(declined), 'switch')
  assert.equal(isSwitchableCase(fallback), false)
  assert.equal(isSwitchableCase(declined), true)
  assert.equal(caseNameOf(declined), 'declined')
  // The marker may also arrive as a structured HEADER condition.
  const structured = rule({
    id: 3,
    matchConditions: [{ source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'risk-hold' }]
  })
  assert.equal(caseKindOf(structured), 'switch')
  assert.equal(caseNameOf(structured), 'risk-hold')
  assert.deepEqual(businessConditions(structured), [])
  // Existence-only matching names nothing: `*` cannot be a header value the SDK sends on purpose.
  const wildcard = rule({ id: 4, matchHeaders: { 'X-Mock-Case': '*' } })
  assert.equal(markerConditionOf(wildcard).wildcard, true)
  assert.equal(caseKindOf(wildcard), 'any')
  assert.equal(isSwitchableCase(wildcard), false)
  // The same verdict for the structured spellings, which is what the SDK payload now lists as conditions
  // instead of advertising a Case named "*" or calling the rule the interface's default.
  const existsCondition = rule({
    id: 6,
    matchConditions: [{ source: 'HEADER', field: 'X-Mock-Case', operator: 'exists' }]
  })
  assert.equal(caseKindOf(existsCondition), 'any')
  assert.equal(isSwitchableCase(existsCondition), false)
  const equalsStar = rule({
    id: 7,
    matchConditions: [{ source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: '*' }]
  })
  assert.equal(markerConditionOf(equalsStar).wildcard, true)
  assert.equal(caseKindOf(equalsStar), 'any')
  assert.equal(caseNameOf(equalsStar), 'pay-default')
  // Both spellings at once: the named read wins, which is what the runtime echoes and what the SDK
  // payload marks switchable, so the workbench cannot be the only view calling it something else.
  const both = rule({
    id: 8,
    matchHeaders: { 'X-Mock-Case': '*' },
    matchConditions: [{ source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'ready' }]
  })
  assert.equal(markerConditionOf(both).wildcard, false)
  assert.equal(caseKindOf(both), 'switch')
  assert.equal(caseNameOf(both), 'ready')
  // An empty legacy value names nothing either, so it is not offered as a Case.
  const blank = rule({ id: 9, matchHeaders: { 'X-Mock-Case': '   ' } })
  assert.equal(caseKindOf(blank), 'any')
  assert.equal(isSwitchableCase(blank), false)
})

test('a Case keyed on business fields is readable, never clickable', () => {
  const vip = rule({
    id: 5,
    name: 'orders-vip',
    matchQuery: { tier: 'vip' },
    sourceIps: '10.0.0.0/8',
    bodyMatchType: 'EQUALS',
    bodyMatchValue: '{"x":1}'
  })
  assert.equal(caseKindOf(vip), 'business')
  assert.equal(isSwitchableCase(vip), false)
  assert.equal(caseNameOf(vip), '')
  assert.deepEqual(businessConditions(vip), [
    { kind: 'query', field: 'tier', operator: 'equals', value: 'vip' },
    { kind: 'body', field: '$', operator: 'equals', value: '{"x":1}' },
    { kind: 'ip', field: 'sourceIp', operator: 'in', value: '10.0.0.0/8' }
  ])
})

test('only a header-safe rule name is offered as a Case name', () => {
  assert.equal(suggestCaseName('余额不足'), '')
  assert.equal(suggestCaseName('card declined'), 'card-declined')
  assert.equal(caseNameOf(rule({ name: '余额不足' })), '')
  assert.equal(describeCase(rule({ name: 'pay / timeout' })).name, 'pay-timeout')
  assert.equal(caseNameOf(rule({ name: 'x'.repeat(70) })), '')
})

test('endpoints group by method+path in platform hit order, newest card first', () => {
  const endpoints = groupByEndpoint([
    rule({ id: 11, name: 'pay-default', priority: 0, updatedAt: '2026-12-19T00:00:00Z' }),
    rule({ id: 12, name: 'pay-timeout', priority: 30, matchHeaders: { 'X-Mock-Case': 'timeout' }, updatedAt: '2026-12-20T00:00:00Z' }),
    rule({ id: 13, name: 'pay-declined', priority: 20, matchHeaders: { 'X-Mock-Case': 'declined' }, updatedAt: '2026-12-18T00:00:00Z' }),
    rule({ id: 14, method: 'GET', path: '/api/pay', name: 'orders-get', updatedAt: '2026-12-17T00:00:00Z' }),
    rule({ id: 15, path: '/api/pay/orders/{id}', name: 'order-detail', updatedAt: '2026-12-16T00:00:00Z' }),
    rule({ id: 16, path: '/api/pay', name: 'gone', enabled: false, updatedAt: '2026-12-21T00:00:00Z' }),
    rule({ id: 17, path: '/api/pay', name: 'other-env', environmentId: 8 }),
    rule({ id: 18, path: '/templates/pay', name: 'pay 模板', enabled: false })
  ], { environmentId: 7, now: NOW })

  assert.deepEqual(endpoints.map((entry) => entry.key),
    ['POST /api/pay', 'GET /api/pay', 'POST /api/pay/orders/{id}'])
  const pay = endpoints[0]
  assert.deepEqual(pay.cases.map((entry) => entry.name), ['timeout', 'declined', 'pay-default', 'gone'])
  assert.deepEqual(pay.cases.map((entry) => entry.switchable), [true, true, false, false])
  assert.equal(pay.switchableCount, 2)
  assert.equal(pay.hasFallback, true)
  assert.equal(pay.lastEditor, 'evans')
  // A disabled rule still counts as "someone touched this interface", but not as an answer.
  assert.equal(pay.lastTouched, Date.parse('2026-12-21T00:00:00Z'))
  assert.equal(pay.liveCount, 3)
  assert.equal(endpoints[1].key, 'GET /api/pay')
  assert.equal(endpoints[2].wildcard, true)
  assert.equal(pay.rules[0].id, 12, 'highest priority first, like the platform')
})

test('the card states say what will happen, not that something is incomplete', () => {
  const onlyCase = groupByEndpoint([
    rule({ id: 21, matchHeaders: { 'X-Mock-Case': 'declined' }, priority: 10 })
  ], { environmentId: 7, now: NOW })[0]
  assert.match(onlyCase.issues.find((issue) => issue.level === 'warning').text, /404 NO_RULE/)
  assert.equal(onlyCase.issues.some((issue) => issue.level === 'info'), false,
    'a hand-switchable Case exists, so the panel is not empty')

  const onlyFallback = groupByEndpoint([rule({ id: 29, name: 'pay-default' })], { environmentId: 7, now: NOW })[0]
  assert.match(onlyFallback.issues.map((issue) => issue.text).join('\n'), /没有可手动切换/)
  assert.equal(onlyFallback.issues.some((issue) => issue.level === 'warning'), false,
    'a plain fallback is a legitimate setup, not something to fix')

  const duplicated = groupByEndpoint([
    rule({ id: 22, name: 'a', matchHeaders: { 'X-Mock-Case': 'declined' }, priority: 20 }),
    rule({ id: 23, name: 'b', matchHeaders: { 'X-Mock-Case': 'DECLINED' }, priority: 30 }),
    rule({ id: 24, name: 'fallback' })
  ], { environmentId: 7, now: NOW })[0]
  assert.match(duplicated.issues.map((issue) => issue.text).join('\n'), /Case 名重复/)

  // No conditions + priority above the fallback = the "default" everyone thinks broke.
  const shadowed = groupByEndpoint([
    rule({ id: 25, name: 'silently-first', priority: 5 }),
    rule({ id: 26, name: 'fallback', priority: 0 })
  ], { environmentId: 7, now: NOW })[0]
  assert.equal(shadowed.cases[0].kind, 'fallback')
  assert.match(shadowed.issues.map((issue) => issue.text).join('\n'), /会盖住兜底/)

  const expired = groupByEndpoint([
    rule({ id: 27, expiresAt: '2026-12-20T12:00:00Z' }),
    rule({ id: 28, name: 'fallback2' })
  ], { environmentId: 7, now: NOW })[0]
  assert.match(expired.issues.map((issue) => issue.text).join('\n'), /已过期/)
  assert.equal(expired.liveCount, 1)
})

test('the impact panel answers "who is affected" without inventing traffic', () => {
  const fallback = rule({ id: 31, name: 'pay-default', priority: 0 })
  const declined = rule({ id: 32, name: 'pay-declined', priority: 20, matchHeaders: { 'X-Mock-Case': 'declined' } })
  const timeout = rule({ id: 33, name: 'pay-timeout', priority: 30, matchHeaders: { 'X-Mock-Case': 'timeout' } })
  const rules = [fallback, declined, timeout]
  const impact = caseImpact(describeCase(timeout), rules, { environmentId: 7, now: NOW })
  assert.deepEqual(impact.shades.map((entry) => entry.id), [32, 31])
  assert.deepEqual(impact.order.map((entry) => entry.id), [33, 32, 31])
  assert.deepEqual({ id: impact.nextIfDisabled.id, priority: impact.nextIfDisabled.priority }, { id: 32, priority: 20 })
  assert.equal(impact.usage, null, 'no hit statistics means null, not a fabricated zero')
  const withUsage = caseImpact(describeCase(declined), rules, { environmentId: 7, now: NOW, usage: { 32: 14 } })
  assert.equal(withUsage.usage, 14)
})

test('making a Case hand-switchable writes the marker the platform already reads', () => {
  const base = rule({ id: 41, name: 'pay-risk', matchQuery: { channel: 'blue' } })
  const marked = withCaseMarker(base, 'risk hold')
  assert.deepEqual(marked.matchHeaders, { 'X-Mock-Case': 'risk-hold' })
  assert.deepEqual(marked.matchQuery, { channel: 'blue' }, 'business conditions stay')
  assert.equal(isSwitchableCase({ ...base, ...marked }), true)
  assert.equal(recommendedPriority('risk-hold', 0), 10)
  assert.equal(recommendedPriority('', 5), 5, 'no marker means no priority claim')

  // A differently-cased twin would read as two conditions to the next person.
  const messy = withCaseMarker({ ...base, matchHeaders: { 'x-mock-case': 'stale' } }, 'fresh')
  assert.deepEqual(messy.matchHeaders, { 'X-Mock-Case': 'fresh' })
  const cleared = withoutCaseMarker(messy)
  assert.deepEqual(cleared.matchHeaders, {})
  assert.equal(markerConditionOf({ ...base, ...cleared }), null)
  // Structured markers are removed too, or the switch would silently stay on.
  const structured = withoutCaseMarker({
    ...base,
    matchConditions: [
      { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'x' },
      { source: 'QUERY', field: 'tier', operator: 'equals', value: 'vip' }
    ]
  })
  assert.deepEqual(structured.matchConditions, [{ source: 'QUERY', field: 'tier', operator: 'equals', value: 'vip' }])
  // An unusable name cannot create a marker: the caller keeps the previous answer.
  assert.deepEqual(withCaseMarker(base, '余额不足').matchHeaders, {})
  assert.equal(markerConditionOf(withCaseMarker(base, '余额不足')), null)
})

test('sequence limits and copy drafts stay honest', () => {
  const stepped = rule({
    id: 51,
    responseSequence: { mode: 'loop', steps: [{ statusCode: 202 }, { statusCode: 200 }] }
  })
  assert.deepEqual(sequenceInfoOf(stepped), { steps: 2, mode: 'loop' })
  assert.equal(sequenceInfoOf(rule()), null)
  const draft = caseDraftFromRule(stepped)
  assert.equal(draft.name, 'pay-default-copy')
  assert.equal(draft.path, '/api/pay')
  assert.deepEqual(draft.responseSequence, stepped.responseSequence)
  assert.notEqual(draft.matchHeaders, stepped.matchHeaders, 'the draft is a copy, not a live reference')
})

test('search covers the interface, the rule name and the Case name', () => {
  const endpoints = groupByEndpoint([
    rule({ id: 61, name: 'pay-default' }),
    rule({ id: 62, name: 'pay-declined', matchHeaders: { 'X-Mock-Case': 'declined' }, priority: 10 }),
    rule({ id: 63, method: 'GET', path: '/api/refunds', name: 'refund-list' })
  ], { environmentId: 7, now: NOW })
  assert.deepEqual(filterEndpoints(endpoints, 'refund').map((entry) => entry.key), ['GET /api/refunds'])
  assert.deepEqual(filterEndpoints(endpoints, 'declined').map((entry) => entry.key), ['POST /api/pay'])
  assert.equal(filterEndpoints(endpoints, '   ').length, 2)
  assert.equal(filterEndpoints(endpoints, 'nothing-here').length, 0)
})

test('rules read back from the API carry JSON text instead of objects', () => {
  // GET /api/projects/{id}/http-rules serializes the match fields as strings; the workbench must read
  // that shape, or a hand-switchable Case is shown as an ordinary fallback.
  const fromApi = {
    id: 71,
    name: 'pay-declined',
    path: '/api/pay',
    method: 'POST',
    priority: 20,
    enabled: true,
    environmentId: 7,
    matchHeaders: '{"X-Mock-Case":"declined"}',
    matchQuery: '{"tenant":"acme"}',
    matchConditions: '[{"source":"HEADER","field":"X-Tenant","operator":"equals","value":"acme"}]',
    updatedAt: '2026-12-20T00:00:00Z'
  }
  const pay = groupByEndpoint([rule({ id: 70, matchHeaders: null }), fromApi], { environmentId: 7, now: NOW })[0]
  assert.deepEqual(pay.cases.map((entry) => entry.name), ['declined', 'pay-default'])
  assert.deepEqual(pay.cases.map((entry) => entry.switchable), [true, false])
  assert.equal(pay.switchableCount, 1)
  assert.deepEqual(businessConditions(fromApi).map((cond) => `${cond.kind}:${cond.field}`),
    ['query:tenant', 'header:X-Tenant'])
  const draft = caseDraftFromRule(fromApi)
  assert.deepEqual(draft.matchHeaders, { 'X-Mock-Case': 'declined' })
  assert.deepEqual(draft.matchQuery, { tenant: 'acme' })
  assert.deepEqual(draft.matchConditions, [fromApi.matchConditions ? JSON.parse(fromApi.matchConditions)[0] : null])
  assert.deepEqual(withCaseMarker({ ...fromApi }, 'timeout').matchHeaders, { 'X-Mock-Case': 'timeout' })
  assert.deepEqual(withoutCaseMarker({ ...fromApi }).matchHeaders, {})
  // Unreadable text is treated as "no condition", never as a crash and never as numbered rows.
  assert.deepEqual(headerMapOf('not json'), {})
  assert.deepEqual(conditionListOf('{'), [])
  assert.equal(markerConditionOf(rule({ matchHeaders: 'garbage' })), null)
})

/** Shaped like the real payload: Jackson omits nulls, so rows arrive with missing keys. */
function stats(overrides = {}) {
  return {
    generatedAt: '2026-12-21T00:00:00Z',
    since: '2026-12-20T00:00:00Z',
    windowHours: 24,
    environment: 'default',
    totals: {
      hits: 4,
      misses: 3,
      rulesWithHits: 2,
      pathsWithMisses: 2,
      orphanRules: 0,
      orphanHits: 0
    },
    rules: [
      {
        ruleId: 32,
        ruleName: 'pay-declined',
        endpointKey: 'POST /api/pay',
        hits: 3,
        lastHitAt: '2026-12-20T23:59:00Z',
        lastLogId: 900,
        lastTraceId: 'tr-b',
        lastRequestMethod: 'POST',
        lastRequestPath: '/api/pay',
        lastRequestQuery: 'tenant=acme',
        lastCaseHeader: 'declined',
        lastCaseName: 'declined',
        lastCaseClaimed: true,
        lastStatus: 200,
        lastDurationMs: 14
      },
      { ruleId: 31, hits: 1, lastHitAt: '2026-12-20T22:00:00Z', lastLogId: 800, lastRuleName: 'pay-default' }
    ],
    endpoints: [
      {
        key: 'POST /api/pay',
        method: 'POST',
        path: '/api/pay',
        hits: 4,
        lastRuleId: 32,
        lastLogId: 900,
        lastTraceId: 'tr-b',
        lastCaseHeader: 'declined',
        lastCaseName: 'declined',
        lastCaseClaimed: true
      }
    ],
    paths: [
      {
        method: 'POST',
        path: '/api/pay',
        misses: 2,
        reasons: { NO_RULE: 2 },
        lastMissAt: '2026-12-20T23:30:00Z',
        lastLogId: 901,
        lastStatus: 404
      },
      {
        method: 'GET',
        path: '/api/orders/77',
        misses: 1,
        reasons: { MISSING_ENV: 1 },
        lastMissAt: '2026-12-20T23:40:00Z',
        lastLogId: 902
      }
    ],
    pathGroupsTruncated: false,
    ...overrides
  }
}

test('the 24h rows become the card and Case numbers without inventing any', () => {
  const index = indexHitStats(stats())
  assert.equal(index.windowHours, 24)
  assert.equal(hitStatsPhase({ index }), 'ready')

  const declined = ruleUsage(index, 32)
  assert.equal(declined.hits, 3)
  assert.equal(ruleUsage(index, 999), null, 'no row means no number, never a fabricated zero')
  assert.equal(ruleUsage(index, 31).lastCaseHeader, undefined, 'the fallback answered an unnamed request')
  assert.equal(evidenceSummary(declined), 'POST /api/pay?tenant=acme · X-Mock-Case: declined · 200 · 14ms')
  assert.equal(evidenceSummary(ruleUsage(index, 31)), '', 'no evidence columns means no evidence line')

  const pay = groupByEndpoint([
    rule({ id: 31, name: 'pay-default', priority: 0 }),
    rule({ id: 32, name: 'pay-declined', priority: 20, matchHeaders: { 'X-Mock-Case': 'declined' } })
  ], { environmentId: 7, now: NOW })[0]
  const usage = endpointUsage(index, pay)
  assert.equal(usage.key, 'POST /api/pay')
  assert.equal(usage.hits, 4, 'the card counts every Case under it')
  assert.equal(usage.lastRuleId, 32, 'and points at the Case that answered last')
  assert.equal(usage.misses, 2)
  assert.deepEqual(usage.reasons, { NO_RULE: 2 })
  assert.equal(usage.hasTraffic, true)
  assert.equal(usage.claim.state, 'claimed', 'the card reads its own newest hit the same way the row does')

  // Rows and totals have to reconcile, or the panel contradicts itself between refreshes.
  assert.equal(Object.values(index.byRule).reduce((sum, row) => sum + row.hits, 0), index.totals.hits)
})

test('fault-injected counts ride the same fold and old payloads still default to zero', () => {
  const faulted = stats({
    totals: { hits: 4, misses: 3, faults: 2, rulesWithHits: 2, pathsWithMisses: 2, orphanRules: 0, orphanHits: 0 },
    rules: [{
      ruleId: 32,
      hits: 3,
      faults: 2,
      lastSummary: '000 mock 故障注入「连接断开」：响应头已发出，响应体（21 字节）未返回，连接由服务端关闭'
    }],
    endpoints: [{
      key: 'POST /api/pay', method: 'POST', path: '/api/pay', hits: 4, faults: 2, lastRuleId: 32, lastLogId: 900
    }]
  })
  const index = indexHitStats(faulted)
  assert.equal(index.totals.faults, 2)
  const pay = groupByEndpoint([rule({ id: 31, name: 'pay-default', priority: 0 })], { environmentId: 7, now: NOW })[0]
  assert.equal(endpointUsage(index, pay).faults, 2)
  assert.equal(ruleUsage(index, 32).faults, 2)
  // 旧 payload 没有 faults 字段时按 0 折叠，卡片不能渲染出 undefined。
  const legacy = indexHitStats(stats())
  assert.equal(legacy.totals.faults, 0)
  assert.equal(endpointUsage(legacy, pay).faults, 0)
})

test('the card names whoever answered its newest hit, and only calls it 兜底 when it is', () => {
  const card = groupByEndpoint([
    rule({ id: 31, name: 'pay-default', priority: 0 }),
    rule({ id: 33, name: 'page-2-only', priority: 10, matchQuery: { page: '2' } })
  ], { environmentId: 7, now: NOW })[0]
  const endpointRow = (lastRuleId, ruleName) => stats({
    endpoints: [{
      key: 'POST /api/pay', method: 'POST', path: '/api/pay', hits: 4, lastRuleId, lastLogId: 910,
      lastRuleName: ruleName, lastCaseHeader: 'nope-xyz', lastCaseClaimed: false, lastStatus: 200
    }]
  })
  const onBusiness = endpointUsage(indexHitStats(endpointRow(33, 'page-2-only')), card)
  assert.equal(onBusiness.claim.state, 'other')
  assert.equal(onBusiness.claim.text,
    '携带 X-Mock-Case: nope-xyz，未匹配任何 Case 规则，由规则「page-2-only」回答')
  const onDefault = endpointUsage(indexHitStats(endpointRow(31, 'pay-default')), card)
  assert.equal(onDefault.claim.state, 'fallback')
  assert.equal(onDefault.claim.text, '携带 X-Mock-Case: nope-xyz，未匹配任何 Case 规则，由兜底规则回答')
})

test('an interface with traffic elsewhere still reads its own quiet Case honestly', () => {
  const index = indexHitStats(stats())
  const refunds = groupByEndpoint([rule({ id: 40, method: 'GET', path: '/api/refunds' })],
    { environmentId: 7, now: NOW })[0]
  const usage = endpointUsage(index, refunds)
  assert.equal(usage.hits, 0)
  assert.equal(usage.misses, 0)
  assert.equal(usage.hasTraffic, false)
  assert.equal(usage.claim.state, 'none', 'a card with no newest hit has no verdict to show')
  assert.equal(ruleUsage(index, 40), null)
})

test('a wildcard card counts the misses of the concrete URLs it covers', () => {
  const index = indexHitStats(stats())
  assert.equal(pathMatchesPattern('/api/orders/{id}', '/api/orders/77'), true)
  assert.equal(pathMatchesPattern('/api/orders/*', '/api/orders/77'), true)
  assert.equal(pathMatchesPattern('/api/orders/*', '/api/orders/77/items'), false, '* stops at the slash')
  assert.equal(pathMatchesPattern('/api/orders/**', '/api/orders/77/items'), true)
  assert.equal(pathMatchesPattern('/api/pay', '/api/pay'), true)
  assert.equal(pathMatchesPattern('/api/pay', '/api/payments'), false)
  assert.equal(pathMatchesPattern('', '/api/pay'), false)

  const card = groupByEndpoint([rule({ id: 41, method: 'GET', path: '/api/orders/{id}' })],
    { environmentId: 7, now: NOW })[0]
  assert.equal(card.wildcard, true)
  const usage = endpointUsage(index, card)
  assert.equal(usage.misses, 1, 'only the URL this pattern covers')
  assert.deepEqual(usage.reasons, { MISSING_ENV: 1 })
  assert.equal(usage.missRows[0].path, '/api/orders/77')
  assert.equal(usage.hits, 0, 'no rule row, so the card says 无命中 rather than 0 from thin air')
})

test('a marker that was sent but never claimed is said out loud', () => {
  const index = indexHitStats(stats())
  // A claimed switch needs no warning: the row may read as an ordinary hit.
  const claimed = caseClaimOf(ruleUsage(index, 32))
  assert.equal(claimed.state, 'claimed')
  assert.equal(claimed.warning, false)
  assert.equal(caseClaimOf(ruleUsage(index, 31)).state, 'none', 'nobody sent a marker')

  // The request the fallback answered: a 200 that means the switch did NOT take.
  const fallback = caseClaimOf({
    lastCaseHeader: 'nope-xyz',
    lastCaseClaimed: false,
    lastStatus: 200
  }, { fallback: true })
  assert.equal(fallback.state, 'fallback')
  assert.equal(fallback.warning, true)
  assert.equal(fallback.text, '携带 X-Mock-Case: nope-xyz，未匹配任何 Case 规则，由兜底规则回答')

  // The same verdict with no proof that the default answer took it must not blame the fallback: a rule
  // matched on business fields, or one reading the marker without naming a Case, lands here too.
  const business = caseClaimOf({
    lastCaseHeader: 'nope-xyz', lastCaseClaimed: false, lastStatus: 200, lastRuleName: 'page-2-only'
  }, { fallback: false })
  assert.equal(business.state, 'other')
  assert.equal(business.warning, true)
  assert.equal(business.text, '携带 X-Mock-Case: nope-xyz，未匹配任何 Case 规则，由规则「page-2-only」回答')
  // And when the evidence has aged out of the name, it still declines to invent a fallback.
  assert.equal(caseClaimOf({ lastCaseHeader: 'nope', lastCaseClaimed: false }).text,
    '携带 X-Mock-Case: nope，未匹配任何 Case 规则，由一条不认领 Case 的规则回答')

  const crossed = caseClaimOf({ lastCaseHeader: 'declined', lastCaseName: 'risk-hold', lastCaseClaimed: false })
  assert.equal(crossed.state, 'other')
  assert.equal(crossed.text, '携带 X-Mock-Case: declined，实际由 Case「risk-hold」回答')

  // A legacy header rule accepts any marker containing its value, so the backend claims it and the row has to
  // say which Case answered rather than pretending the two strings are the same.
  const contained = caseClaimOf({
    lastCaseHeader: 'my-declined-2', lastCaseName: 'declined', lastCaseClaimed: true
  })
  assert.equal(contained.state, 'claimed')
  assert.equal(contained.warning, false)
  assert.equal(contained.text, 'X-Mock-Case: my-declined-2 已生效（由 Case「declined」按包含命中）')
  // Same Case, only the spelling differs: no explanation needed, and a claimed row never warns.
  assert.equal(
    caseClaimOf({ lastCaseHeader: 'DECLINED', lastCaseName: 'declined', lastCaseClaimed: true }).text,
    'X-Mock-Case: DECLINED 已生效'
  )

  // A miss carries the marker but no answering rule, so the panel must not imply the fallback took it.
  const unanswered = caseClaimOf({ lastCaseHeader: 'typo', lastStatus: 404 })
  assert.equal(unanswered.state, 'unanswered')
  assert.equal(unanswered.text, '携带 X-Mock-Case: typo，但没有规则回答这次请求')

  assert.deepEqual(caseClaimOf(null), { state: 'none', text: '', warning: false })
  assert.deepEqual(caseClaimOf({}), { state: 'none', text: '', warning: false })
})

test('the headline counts only the rules still on screen and says where the rest went', () => {
  // A Case was deleted; its two old hits survive retention but own no card.
  const index = indexHitStats(stats({
    totals: { hits: 4, misses: 3, rulesWithHits: 2, pathsWithMisses: 2, orphanRules: 1, orphanHits: 2 }
  }))
  const visible = Object.values(index.byRule).reduce((sum, row) => sum + row.hits, 0)
  const cards = Object.values(index.byEndpoint).reduce((sum, row) => sum + row.hits, 0)
  // The reconciliation the top bar promised: bar == rule rows == card sum, and the extra hits are named.
  assert.equal(visible, index.totals.hits)
  assert.equal(cards, index.totals.hits)
  assert.equal(orphanTrafficNote(index.totals), '另有 2 次命中来自 1 条已删除规则，未计入合计')
  assert.equal(orphanTrafficNote({ orphanHits: 0, orphanRules: 0 }), '', 'nothing to explain')
  assert.equal(orphanTrafficNote({}), '')
  assert.equal(orphanTrafficNote({ orphanHits: 3 }), '另有 3 次命中来自已删除规则，未计入合计')
})

test('the phases behind an empty panel stay four different things', () => {
  assert.equal(hitStatsPhase({ loading: true }), 'loading')
  assert.equal(hitStatsPhase({ error: 'boom', index: indexHitStats(stats()) }), 'error')
  assert.equal(hitStatsPhase({}), 'idle')
  assert.equal(hitStatsPhase({ index: indexHitStats(null) }), 'idle', 'a failed read is not an empty window')
  assert.equal(hitStatsPhase({ index: indexHitStats(stats({
    totals: { hits: 0, misses: 0, rulesWithHits: 0, pathsWithMisses: 0 },
    rules: [], endpoints: [], paths: []
  })) }), 'empty')
  assert.equal(hitStatsPhase({ index: indexHitStats() }), 'idle')
})

test('the console and the SDK panel speak one vocabulary for a condition', async () => {
  const sdk = await import('../../../mock-frontend-sdk/src/marker-labels.js')
  assert.deepEqual(MARKER_OPERATOR_LABEL, sdk.MARKER_OPERATOR_LABEL,
    'a label renamed on one side must fail here, not quietly read differently in the two surfaces')
  const operators = ['equals', 'notEquals', 'contains', 'regex', 'exists', 'notExists', 'in', 'exact', 'json', 'gt', '']
  const values = ['declined', '', '*', '  spaced  ']
  operators.forEach((operator) => {
    values.forEach((value) => {
      const condition = { kind: 'header', field: 'X-Plan', operator, value }
      assert.equal(markerConditionText(condition), sdk.markerConditionText(condition),
        `operator=${operator || '(blank)'} value=${JSON.stringify(value)}`)
    })
  })
})

test('a Case row reads as the matcher\'s sentence, never as an operator literal', () => {
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'equals', value: 'fast' }),
    '完全相等 fast')
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'contains', value: 'fast' }),
    '包含 fast')
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'regex', value: '^fast' }),
    '正则匹配 ^fast')
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'exists' }), '只要头存在')
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'notExists' }), '不带该头')
  assert.equal(markerConditionText({ kind: 'query', field: 'page', operator: 'equals', value: '*' }), '任意值')
  assert.equal(markerConditionText({ kind: 'ip', field: 'sourceIp', operator: 'in', value: '10.0.0.0/8' }),
    '属于列表 10.0.0.0/8')
  // An operator this table has not met yet still has to read as *something*, and never as nothing.
  assert.equal(markerConditionText({ kind: 'header', field: 'X-Plan', operator: 'gt', value: '3' }),
    '完全相等 3')
  const rows = businessConditions({
    matchQuery: { page: '2' },
    matchConditions: JSON.stringify([
      // The write API stores BODY fields as JSONPath ($.amount); the business rows strip that prefix back
      // to the dot path the user typed, so the sentence reads as a business field, not as a JSON pointer.
      { source: 'BODY', field: '$.amount', operator: 'contains', value: '100' },
      { source: 'HEADER', field: 'X-Plan', operator: 'equals', value: 'pro' }
    ]),
    // The legacy body types are not markers, yet they read through the same table: JSON keeps fields the
    // rule never mentioned, so a row that called it 完全相等 would overstate the match.
    bodyMatchType: 'JSON',
    bodyMatchValue: '{"status":"paid"}',
    sourceIps: '10.1.2.3'
  })
  const spoken = rows.map((cond) => `${cond.field} ${markerConditionText(cond)}`).join(' · ')
  assert.equal(spoken,
    'page 完全相等 2 · amount 包含 100 · X-Plan 完全相等 pro · $ 包含这些字段 {"status":"paid"} · sourceIp 属于列表 10.1.2.3')
  assert.ok(!/equals|contains|notExists|json/.test(spoken), spoken)
})

test('the Case detail stays closed until a row is clicked, and clicking it again closes it', () => {
  const cases = [{ id: 11, name: 'declined' }, { id: 12, name: 'cases-fallback' }]
  // Nothing picked is a real state, not "pick the first one": the middle column stays full width.
  assert.equal(pickedCaseOf(cases, null), null)
  assert.equal(pickedCaseOf(cases, undefined), null)
  assert.equal(pickedCaseOf(cases, ''), null)
  // A stale id from a removed row must not resurrect a different Case's panel.
  assert.equal(pickedCaseOf(cases, 999), null)
  assert.equal(pickedCaseOf(cases, 12).name, 'cases-fallback')
  assert.equal(nextCaseSelection(null, 12), 12)
  assert.equal(nextCaseSelection(12, 12), null)
  assert.equal(nextCaseSelection(12, 11), 11)
  assert.equal(nextCaseSelection(null, null), null)
})

test('exampleRequestForCase turns business-field cases into a runnable sample (backlog #3)', () => {
  const rule = {
    id: 7,
    method: 'POST',
    path: '/api/pay/{id}',
    enabled: true,
    matchQuery: JSON.stringify({ channel: 'alipay' }),
    matchConditions: JSON.stringify([
      { source: 'BODY', field: 'user.level', operator: 'equals', value: '3' },
      { source: 'BODY', field: 'couponId', operator: 'exists' },
      { source: 'QUERY', field: 'debug', operator: 'regex', value: '^1$' }
    ])
  }
  const example = exampleRequestForCase(rule, {
    baseUrl: '/mock/PAY/api/pay/1',
    envCode: 'dev'
  })
  assert.equal(example.method, 'POST')
  assert.equal(example.url, '/mock/PAY/api/pay/1?channel=alipay')
  const body = JSON.parse(example.body)
  assert.deepEqual(body, { user: { level: 3 }, couponId: 1 })
  assert.equal(example.headers['X-Mock-Env'], 'dev')
  assert.ok(example.notes.some((note) => note.includes('debug')))
  assert.ok(example.notes.some((note) => note.includes('couponId')))
  assert.ok(example.curl.includes('channel=alipay'))
  assert.ok(example.curl.includes('-d'))
  assert.equal(example.runnable, true)
})

test('exampleRequestForCase drops bodies on GET, skips the case marker header and flags ip-only rules', () => {
  const getRule = {
    id: 8,
    method: 'GET',
    path: '/api/users/1',
    enabled: true,
    matchHeaders: JSON.stringify({ 'X-Mock-Case': 'fast', 'X-Tenant': 'acme' }),
    matchConditions: JSON.stringify([{ source: 'BODY', field: 'flag', operator: 'equals', value: 'true' }])
  }
  const example = exampleRequestForCase(getRule, { baseUrl: '/mock/PAY/api/users/1', envCode: 'dev' })
  assert.equal(example.body, null)
  assert.equal(example.headers['X-Mock-Case'], undefined)
  assert.equal(example.headers['X-Tenant'], 'acme')
  assert.ok(example.notes.some((note) => note.includes('GET/HEAD')))
  const ipOnly = { id: 9, method: 'GET', path: '/api/x', enabled: true, sourceIps: '10.0.0.0/8' }
  assert.ok(exampleRequestForCase(ipOnly, { baseUrl: '/mock/PAY/api/x', envCode: 'dev' })
    .notes.some((note) => note.includes('来源 IP')))
})

test('bodyRowsFromRule exposes only editable dot-field rows, hasFaultInjection reads both shapes', () => {
  const rule = {
    bodyMatchType: 'JSON',
    bodyMatchValue: '{"a":1}',
    matchConditions: JSON.stringify([
      { source: 'BODY', field: 'user.level', operator: 'equals', value: '3' },
      { source: 'HEADER', field: 'X-Mock-Case', operator: 'equals', value: 'fast' }
    ])
  }
  const rows = bodyRowsFromRule(rule)
  assert.equal(rows.length, 1)
  assert.deepEqual(rows[0], { name: 'user.level', operator: 'equals', value: '3' })
  // 后端把字段存成 `$.user.level`，读侧必须剥回点分路径；整串 `$` 仍归 legacy 不进行编辑。
  const stored = bodyRowsFromRule({
    matchConditions: JSON.stringify([
      { source: 'BODY', field: '$.user.level', operator: 'equals', value: 3 },
      { source: 'BODY', field: '$', operator: 'json', value: '{"a":1}' }
    ])
  })
  assert.deepEqual(stored, [{ name: 'user.level', operator: 'equals', value: '3' }])
  const fromStored = exampleRequestForCase({
    id: 21, method: 'POST', path: '/api/pay', enabled: true,
    matchConditions: JSON.stringify([{ source: 'BODY', field: '$.user.level', operator: 'equals', value: 3 }])
  }, { baseUrl: '/mock/PAY/api/pay', envCode: 'dev' })
  assert.deepEqual(JSON.parse(fromStored.body), { user: { level: 3 } })
  assert.equal(hasFaultInjection({ faultInjection: { mode: 'timeout', holdMs: 100 } }), true)
  assert.equal(hasFaultInjection({ faultInjection: '{"mode":"reset"}' }), true)
  assert.equal(hasFaultInjection({ faultInjection: null }), false)
})
