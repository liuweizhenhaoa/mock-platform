import { test } from 'vitest'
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

test('integers above Number.MAX_SAFE_INTEGER keep their exact digits', () => {
  const orderNo = '407614921413627904'
  const cases = [
    [`{"orderNo":${orderNo},"amount":100}`, ['"orderNo"', '407614921413627904,', '"amount": 100']],
    [`[{"path":"orderNo","operator":"eq","value":${orderNo}}]`, ['"value": 407614921413627904']],
    [`{"id":${orderNo}}`, ['"id": 407614921413627904']],
    [`[-${orderNo}, ${orderNo}]`, ['-407614921413627904,', '407614921413627904']]
  ]
  for (const [source, expectedFragments] of cases) {
    const result = formatJsonText(source)
    assert.equal(result.reason, 'valid', source)
    assert.equal(result.changed, true, source)
    for (const fragment of expectedFragments) {
      assert.ok(result.text.includes(fragment), `${source} -> ${result.text}`)
    }
    assert.ok(result.text.includes(orderNo), `${source} lost digits: ${result.text}`)
    // Formatting again must be a no-op, including the literal.
    const again = formatJsonText(result.text)
    assert.equal(again.changed, false, source)
    assert.equal(again.text, result.text, source)
  }
})

test('long decimals and exponents are copied verbatim', () => {
  const longDecimal = '0.123456789012345678901234567890123456789'
  const exponent = '1.7976931348623157e+308'
  const source = `{"rate":${longDecimal},"max":${exponent},"tiny":-${longDecimal}}`
  const result = formatJsonText(source)
  assert.equal(result.reason, 'valid')
  assert.ok(result.text.includes(`"rate": ${longDecimal},`), result.text)
  assert.ok(result.text.includes(`"max": ${exponent},`), result.text)
  assert.ok(result.text.includes(`"tiny": -${longDecimal}`), result.text)
})

test('escaped characters inside strings are preserved byte for byte', () => {
  const source = String.raw`{"note":"line\nbreak \"quoted\" \\ slash","unicode":"\u4f60\u597d","tab":"a\tb"}`
  const result = formatJsonText(source)
  assert.equal(result.reason, 'valid')
  assert.equal(
    result.text,
    String.raw`{
  "note": "line\nbreak \"quoted\" \\ slash",
  "unicode": "\u4f60\u597d",
  "tab": "a\tb"
}`
  )
})

test('content with template variables is never rewritten', () => {
  const valid = '{"orderNo":"{{createdOrderNo}}","batch":"{{run.batchNo}}"}'
  const validResult = formatJsonText(valid)
  assert.equal(validResult.reason, 'template')
  assert.equal(validResult.changed, false)
  assert.equal(validResult.text, valid)

  const notYetJson = '{"amount": {{amount}}, "orderNo": "{{orderNo}}"}'
  const pendingResult = formatJsonText(notYetJson)
  assert.equal(pendingResult.reason, 'template')
  assert.equal(pendingResult.changed, false)
  assert.equal(pendingResult.text, notYetJson)
})
