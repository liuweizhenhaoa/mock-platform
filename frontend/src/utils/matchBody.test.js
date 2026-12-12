import assert from 'node:assert/strict'
import test from 'node:test'
import {
  matchBodyPayload,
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
