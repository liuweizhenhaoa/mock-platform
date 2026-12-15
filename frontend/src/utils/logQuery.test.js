import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  exportLogParams,
  listLogParams,
  logFilterQuery,
  mergeLogFilterQuery,
  readLogFilters,
  sameLogFilterQuery
} from './logQuery.js'

test('list params keep the original empty-filter behaviour', () => {
  assert.deepEqual(listLogParams({
    type: '',
    matched: '',
    environment: 'default',
    traceId: '',
    page: 2,
    size: 50
  }), {
    environment: 'default',
    page: 2,
    size: 50
  })
})

test('matched is converted to a boolean and empty means no filter', () => {
  assert.equal(listLogParams({ matched: 'true' }).matched, true)
  assert.equal(listLogParams({ matched: 'false' }).matched, false)
  assert.equal('matched' in listLogParams({ matched: '' }), false)
})

test('instanceId is additive and does not disturb existing filters', () => {
  assert.deepEqual(listLogParams({
    type: 'HTTP',
    matched: 'true',
    environment: 'staging',
    traceId: 'tr-1',
    instanceId: 'node-a:8081',
    page: 1,
    size: 20
  }), {
    type: 'HTTP',
    matched: true,
    environment: 'staging',
    traceId: 'tr-1',
    instanceId: 'node-a:8081',
    page: 1,
    size: 20
  })
})

test('export omits paging but keeps the instance filter', () => {
  assert.deepEqual(exportLogParams({
    type: 'HTTP',
    matched: 'false',
    instanceId: 'node-b',
    page: 9,
    size: 100
  }), {
    type: 'HTTP',
    matched: false,
    instanceId: 'node-b'
  })
})

test('ruleId and path filters are additive and omitted when empty', () => {
  assert.deepEqual(listLogParams({
    type: 'HTTP',
    ruleId: 12,
    path: '/api/users',
    page: 0,
    size: 20
  }), {
    type: 'HTTP',
    ruleId: 12,
    path: '/api/users',
    page: 0,
    size: 20
  })
  assert.equal('ruleId' in listLogParams({ ruleId: '' }), false)
  assert.equal('path' in listLogParams({ path: '' }), false)
})

test('tradeBatch is additive for list and export and omitted when empty', () => {
  assert.deepEqual(listLogParams({
    type: 'HTTP',
    traceId: 'tr-1',
    tradeBatch: 'BATCH-20261211',
    page: 0,
    size: 20
  }), {
    type: 'HTTP',
    traceId: 'tr-1',
    tradeBatch: 'BATCH-20261211',
    page: 0,
    size: 20
  })
  assert.deepEqual(exportLogParams({
    type: 'HTTP',
    tradeBatch: 'BATCH-20261211'
  }), {
    type: 'HTTP',
    tradeBatch: 'BATCH-20261211'
  })
  assert.equal('tradeBatch' in exportLogParams({ tradeBatch: '' }), false)
})

test('generic request-header filters are additive and omitted when empty', () => {
  assert.deepEqual(listLogParams({
    type: 'HTTP',
    headerName: 'X-Trade-Batch',
    headerValue: 'BATCH-9',
    page: 0,
    size: 20
  }), {
    type: 'HTTP',
    headerName: 'X-Trade-Batch',
    headerValue: 'BATCH-9',
    page: 0,
    size: 20
  })
  assert.deepEqual(exportLogParams({ headerName: 'X-Trace-Id' }), {
    headerName: 'X-Trace-Id'
  })
  assert.equal('headerName' in exportLogParams({ headerName: '' }), false)
  assert.equal('headerValue' in exportLogParams({ headerValue: '' }), false)
})

test('log filters serialize to a canonical query and omit empty values', () => {
  assert.deepEqual(logFilterQuery({
    type: 'HTTP',
    matched: 'true',
    traceId: ' tr-1 ',
    tradeBatch: ' BATCH-1 ',
    headerName: 'X-Trade-Batch',
    headerValue: 'BATCH-1',
    instanceId: 'node-a:8081',
    path: '/pay',
    ruleId: '150',
    ignored: 'x'
  }), {
    type: 'HTTP',
    matched: 'true',
    traceId: 'tr-1',
    tradeBatch: 'BATCH-1',
    headerName: 'X-Trade-Batch',
    headerValue: 'BATCH-1',
    instanceId: 'node-a:8081',
    path: '/pay',
    ruleId: '150'
  })
  assert.deepEqual(logFilterQuery({ type: 'NOPE', matched: 'maybe', path: '  ' }), {})
})

test('readLogFilters restores every field and accepts the batch alias', () => {
  assert.deepEqual(readLogFilters({
    type: 'METHOD',
    matched: 'false',
    traceId: 'tr-2',
    batch: 'BATCH-2',
    headerName: 'X-A',
    headerValue: 'v',
    instanceId: 'node-b',
    path: '/x',
    ruleId: '12'
  }), {
    type: 'METHOD',
    matched: 'false',
    traceId: 'tr-2',
    tradeBatch: 'BATCH-2',
    headerName: 'X-A',
    headerValue: 'v',
    instanceId: 'node-b',
    path: '/x',
    ruleId: '12'
  })
  assert.deepEqual(readLogFilters({ type: 'INVALID', matched: '1' }).type, '')
  assert.equal(readLogFilters({ matched: '1' }).matched, '')
  assert.equal(readLogFilters({ tradeBatch: 'B2', batch: 'B1' }).tradeBatch, 'B1')
})

test('mergeLogFilterQuery keeps selection and returnTo while replacing old filter keys', () => {
  assert.deepEqual(mergeLogFilterQuery({
    id: 822,
    returnTo: '/overview',
    runId: 'RUN-1',
    path: '/old',
    batch: 'OLD-BATCH',
    matched: 'true'
  }, {
    path: '/new',
    tradeBatch: 'NEW-BATCH'
  }), {
    id: 822,
    returnTo: '/overview',
    runId: 'RUN-1',
    path: '/new',
    tradeBatch: 'NEW-BATCH'
  })
})

test('sameLogFilterQuery normalizes aliases, order and empty state', () => {
  assert.equal(sameLogFilterQuery({ id: 1, batch: 'B1', path: '/pay' }, {
    tradeBatch: 'B1',
    path: '/pay'
  }), true)
  assert.equal(sameLogFilterQuery({ id: 1, path: '/pay' }, { path: '/other' }), false)
  assert.equal(sameLogFilterQuery({ id: 1 }, { path: '' }), true)
  assert.equal(sameLogFilterQuery({ batch: 'B1' }, {}), false)
})
