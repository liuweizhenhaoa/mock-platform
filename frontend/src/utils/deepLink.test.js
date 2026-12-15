import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  DEEP_LINK_KEYS,
  DEEP_LINK_STORAGE_KEY,
  buildCheckLink,
  buildMockLink,
  buildPlatformLink,
  buildRadarLink,
  emptyDeepLinkContext,
  extractBatchNo,
  mergeDeepLinkContext,
  persistDeepLinkContext,
  pickDeepLinkParams,
  readDeepLinkContext,
  resolveLogPrefill,
  resolvePlatformBase
} from './deepLink.js'

function memoryStorage(initial = {}) {
  const data = { ...initial }
  return {
    getItem: (key) => (key in data ? data[key] : null),
    setItem: (key, value) => { data[key] = String(value) },
    removeItem: (key) => { delete data[key] },
    dump: () => data
  }
}

test('deep link keys are batch, traceId and runId', () => {
  assert.deepEqual(DEEP_LINK_KEYS, ['batch', 'traceId', 'runId'])
})

test('pickDeepLinkParams keeps only the three known non-blank keys', () => {
  assert.deepEqual(
    pickDeepLinkParams({
      batch: ' B-1 ',
      traceId: ['T-1', 'T-2'],
      runId: '',
      other: 'ignored',
      batchNo: 'ignored'
    }),
    { batch: 'B-1', traceId: 'T-1' }
  )
  assert.deepEqual(pickDeepLinkParams(null), {})
  assert.deepEqual(pickDeepLinkParams({ runId: 123 }), { runId: '123' })
  assert.deepEqual(pickDeepLinkParams({ batch: '   ' }), {})
})

test('mergeDeepLinkContext lets incoming values win per key', () => {
  const current = { batch: 'old-batch', traceId: 'old-trace', runId: '' }
  const merged = mergeDeepLinkContext(current, { batch: 'new-batch', traceId: '  ' })
  assert.deepEqual(merged, { batch: 'new-batch', traceId: 'old-trace', runId: '' })
  assert.deepEqual(emptyDeepLinkContext(), { batch: '', traceId: '', runId: '' })
})

test('deep link context persists to localStorage and tolerates corrupt data', () => {
  const storage = memoryStorage()
  persistDeepLinkContext({ batch: 'B-9', traceId: 'T-9' }, storage)
  assert.deepEqual(JSON.parse(storage.dump()[DEEP_LINK_STORAGE_KEY]), { batch: 'B-9', traceId: 'T-9', runId: '' })
  assert.deepEqual(readDeepLinkContext(storage), { batch: 'B-9', traceId: 'T-9', runId: '' })

  persistDeepLinkContext(emptyDeepLinkContext(), storage)
  assert.equal(storage.dump()[DEEP_LINK_STORAGE_KEY], undefined)
  assert.deepEqual(readDeepLinkContext(storage), emptyDeepLinkContext())

  const corrupt = memoryStorage({ [DEEP_LINK_STORAGE_KEY]: '{not-json' })
  assert.deepEqual(readDeepLinkContext(corrupt), emptyDeepLinkContext())
})

test('platform bases default to local ports and can be overridden by env', () => {
  const env = {}
  assert.equal(resolvePlatformBase('mock', env), 'http://localhost:5173/')
  assert.equal(resolvePlatformBase('radar', env), 'http://127.0.0.1:8767/')
  assert.equal(resolvePlatformBase('check', env), 'http://127.0.0.1:8000/')

  const custom = {
    VITE_MOCK_BASE_URL: 'https://mock.example.test',
    VITE_RADAR_BASE_URL: 'https://radar.example.test/base//',
    VITE_CHECK_BASE_URL: 'https://check.example.test/'
  }
  assert.equal(resolvePlatformBase('mock', custom), 'https://mock.example.test/')
  assert.equal(resolvePlatformBase('radar', custom), 'https://radar.example.test/base/')
  assert.equal(resolvePlatformBase('check', custom), 'https://check.example.test/')
})

test('buildRadarLink / buildCheckLink build root links with batch and traceId', () => {
  const env = {}
  assert.equal(
    buildRadarLink({ batch: 'B-100', traceId: 'T-200' }, env),
    'http://127.0.0.1:8767/?batch=B-100&traceId=T-200'
  )
  assert.equal(
    buildCheckLink({ batch: 'B-100', traceId: 'T-200', runId: 'R-1' }, env),
    'http://127.0.0.1:8000/?batch=B-100&traceId=T-200&runId=R-1'
  )
  assert.equal(buildMockLink({ traceId: 'T 1/2' }, env), 'http://localhost:5173/?traceId=T+1%2F2')
  assert.equal(buildRadarLink({}, env), 'http://127.0.0.1:8767/')
  assert.equal(buildCheckLink({ batch: '  ' }, env), 'http://127.0.0.1:8000/')
})

test('buildPlatformLink strips trailing slashes from configured bases and encodes values', () => {
  const env = { VITE_CHECK_BASE_URL: 'http://check.internal:9000//' }
  const link = buildPlatformLink('check', { batch: 'A&B=1', traceId: '中文' }, { env })
  assert.equal(link, 'http://check.internal:9000/?batch=A%26B%3D1&traceId=%E4%B8%AD%E6%96%87')
})

test('resolveLogPrefill applies stored context when the route has no explicit filter', () => {
  const context = { batch: 'B-CTX', traceId: 'T-CTX', runId: 'R-CTX' }
  assert.deepEqual(resolveLogPrefill({}, context), { traceId: 'T-CTX', tradeBatch: 'B-CTX' })
  assert.deepEqual(resolveLogPrefill({ foo: 'bar' }, context), { traceId: 'T-CTX', tradeBatch: 'B-CTX' })
  // runId has no log column and is never copied into filters.
  assert.deepEqual(resolveLogPrefill({}, { runId: 'R-CTX' }), { traceId: '', tradeBatch: '' })
})

test('resolveLogPrefill prefers explicit route query and never mixes stored context in', () => {
  const context = { batch: 'B-CTX', traceId: 'T-CTX' }
  assert.deepEqual(
    resolveLogPrefill({ traceId: 'T-ROUTE' }, context),
    { traceId: 'T-ROUTE', tradeBatch: '' }
  )
  assert.deepEqual(
    resolveLogPrefill({ batch: 'B-ROUTE' }, context),
    { traceId: '', tradeBatch: 'B-ROUTE' }
  )
  assert.deepEqual(
    resolveLogPrefill({ tradeBatch: 'B-ALIAS' }, context),
    { traceId: '', tradeBatch: 'B-ALIAS' }
  )
  assert.deepEqual(
    resolveLogPrefill({ ruleId: '12' }, context),
    { traceId: '', tradeBatch: '' }
  )
})

test('extractBatchNo checks explicit fields, headers and JSON body in order', () => {
  assert.equal(extractBatchNo({ batch: 'B1', tradeBatch: 'B2' }), 'B1')
  assert.equal(extractBatchNo({ tradeBatch: 'B2', headerText: 'X-Trade-Batch: B3' }), 'B2')
  assert.equal(
    extractBatchNo({ headerText: 'Content-Type: application/json\nX-Trade-Batch: B3' }),
    'B3'
  )
  assert.equal(
    extractBatchNo({ headers: { 'x-batch-no': 'B4' }, responseHeaders: { 'X-Batch': 'B5' } }),
    'B4'
  )
  assert.equal(
    extractBatchNo({ responseHeaders: { 'X-Batch': 'B5' }, body: '{"batchNo":"B6"}' }),
    'B5'
  )
  assert.equal(extractBatchNo({ body: '{"data":{"tradeBatch":"B6"}}' }), 'B6')
  assert.equal(extractBatchNo({ body: '{"batchNo": 778899}' }), '778899')
  assert.equal(extractBatchNo({ body: 'not-json' }), '')
  assert.equal(extractBatchNo({}), '')
})
