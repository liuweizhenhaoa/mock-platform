import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  httpRuleFilterQuery,
  mergeHttpRuleFilterQuery,
  parseRuleId,
  readHttpRuleFilters,
  ruleBelongsToEnvironment,
  sameHttpRuleFilterQuery,
  sameRuleQuery,
  withRuleIdQuery
} from './ruleQuery.js'

test('parseRuleId accepts positive integers only', () => {
  assert.equal(parseRuleId('150'), 150)
  assert.equal(parseRuleId(150), 150)
  assert.equal(parseRuleId(['221', '150']), 221)
  assert.equal(parseRuleId(' 42 '), 42)
  assert.equal(parseRuleId(''), null)
  assert.equal(parseRuleId('abc'), null)
  assert.equal(parseRuleId('12.5'), null)
  assert.equal(parseRuleId(0), null)
  assert.equal(parseRuleId('-3'), null)
  assert.equal(parseRuleId(undefined), null)
})

test('withRuleIdQuery writes id while preserving other query state', () => {
  assert.deepEqual(withRuleIdQuery({ returnTo: '/logs', editRuleId: '68', id: '221' }, 150), {
    returnTo: '/logs',
    editRuleId: '68',
    id: '150'
  })
  assert.deepEqual(withRuleIdQuery({ id: '150', returnTo: '/logs' }, null), {
    returnTo: '/logs'
  })
})

test('withRuleIdQuery can drop editRuleId and transient create keys', () => {
  assert.deepEqual(withRuleIdQuery({
    editRuleId: '68',
    returnTo: '/logs',
    id: '221'
  }, 150, { dropEditRuleId: true }), {
    returnTo: '/logs',
    id: '150'
  })
  assert.deepEqual(withRuleIdQuery({
    id: '150',
    editRuleId: '68',
    new: '1',
    method: 'POST',
    path: '/pay',
    fromLogId: '5',
    templateId: '3',
    import: '1',
    curl: '1',
    returnTo: '/logs'
  }, 150, { dropEditRuleId: true, dropTransient: true }), {
    id: '150',
    returnTo: '/logs'
  })
  assert.deepEqual(withRuleIdQuery({ id: '150', path: '/pay' }, 'bad'), {
    path: '/pay'
  })
})

test('sameRuleQuery is order independent and ignores empty values', () => {
  assert.equal(sameRuleQuery({ id: '150', returnTo: '/logs' }, { returnTo: '/logs', id: 150 }), true)
  assert.equal(sameRuleQuery({ id: '150' }, { id: '221' }), false)
  assert.equal(sameRuleQuery({ id: undefined, returnTo: '/logs' }, { returnTo: '/logs' }), true)
})

test('ruleBelongsToEnvironment accepts rules scoped to the current environment', () => {
  assert.equal(ruleBelongsToEnvironment({ id: 1, environmentId: 3 }, 3), true)
  assert.equal(ruleBelongsToEnvironment({ id: 1, environmentId: 4 }, 3), false)
  assert.equal(ruleBelongsToEnvironment({ id: 1, environmentId: null }, 3), true)
  assert.equal(ruleBelongsToEnvironment(null, 3), false)
})

test('httpRuleFilterQuery keeps canonical non-empty filters', () => {
  assert.deepEqual(httpRuleFilterQuery({
    searchKeyword: ' pay-balance ',
    statusFilter: 'enabled',
    methodFilter: 'post'
  }), {
    q: 'pay-balance',
    status: 'enabled',
    httpMethod: 'POST'
  })
  assert.deepEqual(httpRuleFilterQuery({
    searchKeyword: '',
    statusFilter: 'all',
    methodFilter: 'ALL'
  }), {})
  assert.deepEqual(httpRuleFilterQuery({
    searchKeyword: '   ',
    statusFilter: 'bogus',
    methodFilter: 'TRACE'
  }), {})
})

test('readHttpRuleFilters restores every field with safe defaults', () => {
  assert.deepEqual(readHttpRuleFilters({
    q: ' pay-balance ',
    status: 'template',
    httpMethod: 'post'
  }), {
    searchKeyword: 'pay-balance',
    statusFilter: 'template',
    methodFilter: 'POST'
  })
  assert.deepEqual(readHttpRuleFilters({
    q: ['pay', 'other'],
    status: 'unknown',
    httpMethod: 'unknown'
  }), {
    searchKeyword: 'pay',
    statusFilter: 'all',
    methodFilter: 'all'
  })
  assert.deepEqual(readHttpRuleFilters({}), {
    searchKeyword: '',
    statusFilter: 'all',
    methodFilter: 'all'
  })
})

test('mergeHttpRuleFilterQuery replaces filters and preserves id and other query state', () => {
  assert.deepEqual(mergeHttpRuleFilterQuery({
    id: '150',
    editRuleId: '68',
    returnTo: '/logs',
    q: 'old',
    status: 'disabled',
    httpMethod: 'PUT',
    path: '/prefill'
  }, {
    searchKeyword: 'pay-balance',
    statusFilter: 'enabled',
    methodFilter: 'GET'
  }), {
    id: '150',
    editRuleId: '68',
    returnTo: '/logs',
    path: '/prefill',
    q: 'pay-balance',
    status: 'enabled',
    httpMethod: 'GET'
  })
  assert.deepEqual(mergeHttpRuleFilterQuery({
    id: '150',
    q: 'pay',
    status: 'enabled',
    httpMethod: 'POST'
  }, {
    searchKeyword: '',
    statusFilter: 'all',
    methodFilter: 'all'
  }), {
    id: '150'
  })
})

test('sameHttpRuleFilterQuery normalizes empty state and field casing', () => {
  assert.equal(sameHttpRuleFilterQuery(
    { searchKeyword: ' pay ', statusFilter: 'enabled', methodFilter: 'post' },
    { searchKeyword: 'pay', statusFilter: 'enabled', methodFilter: 'POST' }
  ), true)
  assert.equal(sameHttpRuleFilterQuery(
    { searchKeyword: '', statusFilter: 'all', methodFilter: 'all' },
    {}
  ), true)
  assert.equal(sameHttpRuleFilterQuery(
    { searchKeyword: 'pay' },
    { searchKeyword: 'refund' }
  ), false)
})
