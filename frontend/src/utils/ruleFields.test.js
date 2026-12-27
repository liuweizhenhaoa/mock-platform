import { test } from 'vitest'
import assert from 'node:assert/strict'
import { SEQUENCE_MODES, ipSpecError, ipTokenValid, sequenceStepsError } from './ruleFields.js'

test('source IP conditions accept the forms the platform parses', () => {
  assert.equal(ipSpecError(''), '')
  assert.equal(ipSpecError('10.0.0.0/8'), '')
  assert.equal(ipSpecError('127.0.0.1, ::1'), '')
  assert.equal(ipSpecError('192.168.1.0/24; 10.0.0.1'), '')
  assert.match(ipSpecError('10.0.0.0/99'), /不合法/)
  assert.match(ipSpecError('300.1.1.1'), /不合法/)
  assert.match(ipSpecError('example.com'), /不合法/)
  assert.equal(ipTokenValid('fe80::1/64'), true)
  assert.equal(ipTokenValid('fe80::1/129'), false)
})

test('sequence limits are stated before the server rejects them', () => {
  assert.equal(sequenceStepsError(null), '')
  assert.equal(sequenceStepsError({ mode: 'last', steps: [{ statusCode: 200 }] }), '')
  assert.equal(sequenceStepsError({ mode: 'last', steps: [] }), '响应序列至少需要 1 步')
  assert.match(sequenceStepsError({ steps: Array.from({ length: 21 }, () => ({})) }), /最多 20 步/)
  assert.match(sequenceStepsError({ steps: [{ statusCode: 99 }] }), /第 1 步状态码/)
  assert.match(sequenceStepsError({ steps: [{}, { delayMs: 70000 }] }), /第 2 步延迟/)
  assert.match(sequenceStepsError({ steps: [{ responseBody: '{oops' }] }), /第 1 步响应体 JSON 非法/)
  // A template body is rendered server-side, so it is not JSON at save time.
  assert.equal(sequenceStepsError({ steps: [{ responseBody: '{"id":"{{uuid}}"}' }] }), '')
  // Non-JSON responses must not be forced through JSON.parse.
  assert.equal(sequenceStepsError({ steps: [{ responseBody: 'plain', contentType: 'text/plain' }] }), '')
  assert.equal(sequenceStepsError({ mode: 'random', steps: [{ statusCode: 200, weight: 9 }, { statusCode: 503, weight: 1 }] }), '')
  assert.equal(sequenceStepsError({ mode: 'random', steps: [{ statusCode: 200 }] }), '')
  assert.match(sequenceStepsError({ mode: 'shuffle', steps: [{ statusCode: 200 }] }), /只支持 last、loop 或 random/)
  assert.match(sequenceStepsError({ mode: 'random', steps: [{ weight: 0 }] }), /第 1 步权重需在 1-1000 之间/)
  assert.match(sequenceStepsError({ mode: 'random', steps: [{ weight: 1 }, { weight: 1001 }] }), /第 2 步权重需在 1-1000 之间/)
  assert.match(sequenceStepsError({ mode: 'random', steps: [{ weight: 1.5 }] }), /第 1 步权重需在 1-1000 之间/)
  assert.deepEqual(SEQUENCE_MODES, ['last', 'loop', 'random'])
})
