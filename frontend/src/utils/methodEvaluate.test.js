import assert from 'node:assert/strict'
import { test } from 'vitest'
import { evaluateEnvironmentOrder, evaluatePrefill } from './methodEvaluate.js'

test('无参数条件的规则预填空数组，等同探针的无参上报形态', () => {
  const prefill = evaluatePrefill({ argMatchType: 'NONE', argMatchValue: null })
  assert.equal(prefill.args, '[]')
  assert.match(prefill.hint, /JSON 数组/)
})

test('CONTAINS 用 JSON 数组包裹期望值，保证整段文本包含它', () => {
  const prefill = evaluatePrefill({ argMatchType: 'CONTAINS', argMatchValue: 'order-1001' })
  assert.equal(prefill.args, '["order-1001"]')
  assert.ok(prefill.args.includes('order-1001'))
  assert.match(prefill.hint, /CONTAINS/)
})

test('EQUALS 比对整段参数文本，示例必须就是期望值本身', () => {
  const prefill = evaluatePrefill({ argMatchType: 'EQUALS', argMatchValue: '["a", "b"]' })
  assert.equal(prefill.args, '["a", "b"]')
  assert.match(prefill.hint, /精确比对/)
})

test('REGEX 示例不保证命中，提示要求改成真实参数', () => {
  const prefill = evaluatePrefill({ argMatchType: 'REGEX', argMatchValue: '\\d{4}' })
  assert.equal(prefill.args, '["\\\\d{4}"]')
  assert.match(prefill.hint, /不保证命中/)
})

test('缺失或异常规则对象退回空参数示例而不是抛错', () => {
  assert.equal(evaluatePrefill(null).args, '[]')
  assert.equal(evaluatePrefill({ argMatchType: '' }).args, '[]')
  assert.equal(evaluatePrefill({ argMatchType: 'CONTAINS', argMatchValue: '   ' }).args, '[]')
  assert.equal(evaluatePrefill({ argMatchType: 'WEIRD', argMatchValue: 'x' }).args, '[]')
})

test('环境下拉把规则所属环境排到首位，其余保持原序', () => {
  const envs = [{ code: 'dev', name: '开发' }, { code: 'staging', name: '预发' }]
  assert.deepEqual(evaluateEnvironmentOrder(envs, 'staging').map((env) => env.code), ['staging', 'dev'])
  assert.deepEqual(evaluateEnvironmentOrder(envs, '').map((env) => env.code), ['dev', 'staging'])
  assert.deepEqual(evaluateEnvironmentOrder(envs, 'ghost').map((env) => env.code), ['dev', 'staging'])
  assert.deepEqual(evaluateEnvironmentOrder(null, 'dev'), [])
})
