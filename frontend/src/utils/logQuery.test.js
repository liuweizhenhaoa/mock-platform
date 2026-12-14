import assert from 'node:assert/strict'
import test from 'node:test'
import { exportLogParams, listLogParams } from './logQuery.js'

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
