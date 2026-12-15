import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  matchBodyConditionFromRow,
  matchBodyConditionsFromRows,
  matchBodyPayload,
  matchBodyRowError,
  matchBodyRowsFromValue,
  matchBodyTextFromRows,
  parseMatchBody,
  prettyMatchBody,
  validateMatchBody
} from './matchBody.js'

test('treats empty values as no conditions', () => {
  assert.deepEqual(parseMatchBody(null), [])
  assert.deepEqual(parseMatchBody(''), [])
  assert.deepEqual(parseMatchBody('   '), [])
  assert.equal(matchBodyPayload(''), null)
})

test('accepts arrays and JSON strings, and pretty-prints stored text for editing', () => {
  const conditions = [{ path: 'amount', operator: 'gte', value: 1000 }]
  assert.deepEqual(parseMatchBody(conditions), conditions)
  assert.deepEqual(parseMatchBody(JSON.stringify(conditions)), conditions)
  assert.equal(matchBodyPayload(JSON.stringify(conditions)).length, 1)
  assert.match(prettyMatchBody(JSON.stringify(conditions)), /"operator": "gte"/)
  assert.equal(prettyMatchBody('[]'), '')
})

test('rejects malformed JSON and non-array payloads', () => {
  assert.match(validateMatchBody('{'), /JSON 非法/)
  assert.match(validateMatchBody('{"path":"amount"}'), /必须是 JSON 数组/)
})

test('validates paths, operators, numeric and regex values', () => {
  assert.equal(validateMatchBody('[{"path":"order.amount","operator":"gte","value":"100.5"}]'), '')
  assert.equal(validateMatchBody('[{"path":"items[0].sku","operator":"exists"}]'), '')
  assert.match(validateMatchBody('[{"path":"","operator":"equals","value":1}]'), /缺少 path/)
  assert.match(validateMatchBody('[{"path":"amount","operator":"gt","value":"abc"}]'), /需要数字/)
  assert.match(validateMatchBody('[{"path":"batchNo","operator":"regex","value":"["}]'), /正则非法/)
  assert.match(validateMatchBody('[{"path":"amount","operator":"equals","value":null}]'), /需要 value/)
  assert.match(validateMatchBody('[{"path":"amount","operator":"in","value":1}]'), /operator 必须是/)
})

test('round-trips existing conditions through editable rows without changing scalar types', () => {
  const stored = [
    { path: 'order.amount', operator: 'gte', value: 1000 },
    { path: 'buyer.vip', operator: 'equals', value: true },
    { path: 'channel', operator: 'equals', value: '1000' },
    { path: 'coupon', operator: 'exists' }
  ]
  const rows = matchBodyRowsFromValue(stored)
  assert.equal(rows.length, 4)
  assert.equal(rows[0].valueType, 'number')
  assert.equal(rows[1].valueType, 'boolean')
  assert.equal(rows[2].valueType, 'string')
  assert.deepEqual(matchBodyConditionsFromRows(rows), stored)
  assert.deepEqual(rows.map((row) => matchBodyRowError(row)), ['', '', '', ''])
  assert.deepEqual(matchBodyPayload(matchBodyTextFromRows(rows)), stored)
})

test('new rows infer numbers and booleans, and exists maps to true/false', () => {
  assert.deepEqual(
    matchBodyConditionFromRow({ path: 'amount', operator: 'gt', valueText: '12.5' }),
    { path: 'amount', operator: 'gt', value: 12.5 }
  )
  assert.deepEqual(
    matchBodyConditionFromRow({ path: 'vip', operator: 'equals', valueText: 'true' }),
    { path: 'vip', operator: 'equals', value: true }
  )
  assert.deepEqual(
    matchBodyConditionFromRow({ path: 'coupon', operator: 'exists', valueText: 'false' }),
    { path: 'coupon', operator: 'exists', value: false }
  )
  assert.match(matchBodyRowError({ path: '', operator: 'equals', valueText: '1' }), /缺少 path/)
})
