import test from 'node:test'
import assert from 'node:assert/strict'
import { formatJsonText } from './jsonFormat.js'

test('pretty-prints valid JSON objects with two-space indentation', () => {
  const result = formatJsonText('{"user":{"name":"alice","tags":["a","b"]}}')
  assert.equal(result.reason, 'valid')
  assert.equal(result.changed, true)
  assert.equal(
    result.text,
    '{\n  "user": {\n    "name": "alice",\n    "tags": [\n      "a",\n      "b"\n    ]\n  }\n}'
  )
})

test('pretty-prints JSON arrays', () => {
  const result = formatJsonText('[{"path":"amount","operator":"gte","value":1000}]')
  assert.equal(result.changed, true)
  assert.equal(result.text, '[\n  {\n    "path": "amount",\n    "operator": "gte",\n    "value": 1000\n  }\n]')
})

test('already formatted JSON is left as is', () => {
  const pretty = '{\n  "ok": true\n}'
  const result = formatJsonText(pretty)
  assert.equal(result.changed, false)
  assert.equal(result.text, pretty)
})

test('invalid JSON is returned unchanged', () => {
  const broken = '{"user": {"name": "alice"}'
  const result = formatJsonText(broken)
  assert.equal(result.reason, 'invalid')
  assert.equal(result.changed, false)
  assert.equal(result.text, broken)
})

test('scalars and null are not treated as JSON objects', () => {
  for (const scalar of ['"alice"', '42', 'true', 'null']) {
    const result = formatJsonText(scalar)
    assert.equal(result.reason, 'scalar', scalar)
    assert.equal(result.changed, false, scalar)
    assert.equal(result.text, scalar, scalar)
  }
})

test('plain text is reported as invalid JSON', () => {
  const result = formatJsonText('plain text')
  assert.equal(result.reason, 'invalid')
  assert.equal(result.changed, false)
  assert.equal(result.text, 'plain text')
})

test('empty input stays untouched', () => {
  for (const empty of ['', '   ', '\n', undefined]) {
    const result = formatJsonText(empty)
    assert.equal(result.reason, 'empty')
    assert.equal(result.changed, false)
  }
})
