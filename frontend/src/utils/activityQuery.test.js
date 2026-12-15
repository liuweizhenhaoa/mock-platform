import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  activityFilterQuery,
  appliedActivityFilterQuery,
  hasPendingActivityFilters,
  mergeActivityFilterQuery,
  readActivityFilters,
  sameActivityFilterQuery
} from './activityQuery.js'

test('activity filters serialize including ISO date range', () => {
  const from = new Date('2026-12-01T00:00:00.000Z')
  const to = new Date('2026-12-14T23:59:59.000Z')
  assert.deepEqual(activityFilterQuery({
    environment: 'dev',
    actor: 'local',
    action: 'UPDATED',
    resourceType: 'HTTP_RULE'
  }, [from, to]), {
    environment: 'dev',
    actor: 'local',
    action: 'UPDATED',
    resourceType: 'HTTP_RULE',
    from: '2026-12-01T00:00:00.000Z',
    to: '2026-12-14T23:59:59.000Z'
  })
  assert.deepEqual(activityFilterQuery({ actor: '  ', environment: '' }, []), {})
})

test('readActivityFilters restores inputs and date range, dates invalid are ignored', () => {
  const parsed = readActivityFilters({
    environment: 'dev',
    actor: 'local',
    action: 'UPDATED',
    resourceType: 'HTTP_RULE',
    from: '2026-12-01T00:00:00.000Z',
    to: '2026-12-14T23:59:59.000Z'
  })
  assert.deepEqual(parsed.filters, {
    environment: 'dev',
    actor: 'local',
    action: 'UPDATED',
    resourceType: 'HTTP_RULE'
  })
  assert.equal(parsed.dateRange.length, 2)
  assert.equal(parsed.dateRange[0].toISOString(), '2026-12-01T00:00:00.000Z')
  assert.equal(parsed.dateRange[1].toISOString(), '2026-12-14T23:59:59.000Z')
  assert.deepEqual(readActivityFilters({ from: 'not-a-date', to: 'also-bad' }).dateRange, [])
})

test('mergeActivityFilterQuery preserves selection id and replaces filters', () => {
  assert.deepEqual(mergeActivityFilterQuery({
    id: 211,
    returnTo: '/overview',
    actor: 'old',
    action: 'CREATED',
    from: '2026-01-01T00:00:00.000Z'
  }, {
    actor: 'local',
    environment: 'dev'
  }, []), {
    id: 211,
    returnTo: '/overview',
    actor: 'local',
    environment: 'dev'
  })
})

test('sameActivityFilterQuery compares normalized filter state only', () => {
  const from = new Date('2026-12-01T00:00:00.000Z')
  const to = new Date('2026-12-02T00:00:00.000Z')
  const query = {
    id: 9,
    actor: 'local',
    environment: 'dev',
    from: from.toISOString(),
    to: to.toISOString()
  }
  assert.equal(sameActivityFilterQuery(query, {
    actor: 'local',
    environment: 'dev'
  }, [from, to]), true)
  assert.equal(sameActivityFilterQuery(query, { actor: 'other', environment: 'dev' }, [from, to]), false)
  assert.equal(sameActivityFilterQuery({ id: 9 }, { actor: '' }, []), true)
  assert.equal(sameActivityFilterQuery({ actor: 'local' }, { actor: 'local', action: 'DELETED' }, []), false)
})

test('appliedActivityFilterQuery only returns filters already active in the URL', () => {
  assert.deepEqual(appliedActivityFilterQuery({
    id: 211,
    actor: 'alice',
    environment: 'dev',
    from: '2026-12-01T00:00:00.000Z',
    to: '2026-12-14T23:59:59.000Z'
  }), {
    environment: 'dev',
    actor: 'alice',
    from: '2026-12-01T00:00:00.000Z',
    to: '2026-12-14T23:59:59.000Z'
  })
  assert.deepEqual(appliedActivityFilterQuery({ id: 211 }), {})
  assert.deepEqual(appliedActivityFilterQuery({ from: 'bad', to: 'bad', actor: '  ' }), {})
})

test('hasPendingActivityFilters flags unsubmitted input without leaking it', () => {
  const from = new Date('2026-12-01T00:00:00.000Z')
  const to = new Date('2026-12-02T00:00:00.000Z')
  const query = { id: 211, actor: 'alice', from: from.toISOString(), to: to.toISOString() }
  assert.equal(hasPendingActivityFilters(query, {
    actor: 'R13-PENDING-ACTOR',
    environment: '',
    action: '',
    resourceType: ''
  }, []), true)
  assert.equal(hasPendingActivityFilters(query, {
    actor: 'alice',
    environment: '',
    action: '',
    resourceType: ''
  }, [from, to]), false)
  assert.equal(hasPendingActivityFilters(query, {
    actor: 'alice ',
    environment: '',
    action: '',
    resourceType: ''
  }, [from, to]), false)
  assert.equal(hasPendingActivityFilters({ id: 211 }, {
    actor: 'R13-PENDING-ACTOR'
  }, []), true)
  assert.equal(hasPendingActivityFilters({ id: 211 }, {}, []), false)
})

test('activityResourceLocation routes HTTP/METHOD rules with editRuleId', async () => {
  const { activityResourceLocation } = await import('./activityQuery.js')
  assert.deepEqual(activityResourceLocation({
    resourceType: 'HTTP_RULE',
    resourceId: 68,
    environmentCode: 'dev'
  }, { projectCode: 'PAY', envCode: 'test' }), {
    path: '/p/PAY/e/dev/http-rules',
    query: { editRuleId: '68' }
  })
  assert.deepEqual(activityResourceLocation({
    resourceType: 'METHOD_RULE',
    resourceId: 12,
    environmentCode: ''
  }, { projectCode: 'PAY', envCode: 'test' }), {
    path: '/p/PAY/e/test/method-rules',
    query: { editRuleId: '12' }
  })
})

test('activityResourceLocation carries MQ topicId from event detail', async () => {
  const { activityResourceLocation, parseActivityDetail } = await import('./activityQuery.js')
  assert.deepEqual(activityResourceLocation({
    resourceType: 'MQ_RULE',
    resourceId: 9,
    environmentCode: 'dev',
    detail: JSON.stringify({ topicId: 31, topicName: 'orders' })
  }, { projectCode: 'PAY', envCode: 'dev' }), {
    path: '/p/PAY/e/dev/mq',
    query: { id: '9', topicId: '31' }
  })
  assert.deepEqual(activityResourceLocation({
    resourceType: 'MQ_RULE',
    resourceId: 9,
    environmentCode: 'dev',
    detail: 'not-json'
  }, { projectCode: 'PAY', envCode: 'dev' }), {
    path: '/p/PAY/e/dev/mq',
    query: { id: '9' }
  })
  assert.deepEqual(parseActivityDetail({ topicId: 3 }), { topicId: 3 })
  assert.deepEqual(parseActivityDetail('not-json'), {})
  assert.equal(activityResourceLocation({ resourceType: 'ENVIRONMENT', resourceId: 1 }, {
    projectCode: 'PAY', envCode: 'dev'
  }), null)
  assert.equal(activityResourceLocation({ resourceType: 'HTTP_RULE', resourceId: 1 }, {
    projectCode: '', envCode: 'dev'
  }), null)
})
