import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  businessConditions,
  caseDraftFromRule,
  caseImpact,
  caseKindOf,
  caseNameOf,
  conditionListOf,
  describeCase,
  endpointIssues,
  filterEndpoints,
  groupByEndpoint,
  headerMapOf,
  isSwitchableCase,
  markerConditionOf,
  recommendedPriority,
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
