import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  DEFAULT_FAULT_HOLD_MS,
  FAULT_MODES,
  MAX_FAULT_HOLD_MS,
  MIN_FAULT_HOLD_MS,
  RESPONSE_PRESETS,
  SEQUENCE_MODES,
  describeFault,
  faultHoldMs,
  faultInjectionError,
  ipSpecError,
  ipTokenValid,
  responsePresetOf,
  responsePresetPatch,
  sequenceStepsError,
  stepFaultChoice,
  stepFaultError,
  stepFaultPatch
} from './ruleFields.js'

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

test('四个响应预设只写一次真实字段，默认正常且不会互相叠加', () => {
  assert.deepEqual(FAULT_MODES, ['none', 'timeout', 'reset'])
  assert.deepEqual(RESPONSE_PRESETS.map((preset) => preset.value), ['normal', 'slow', 'timeout', 'reset'])
  // 反推当前预设：故障优先，其次才是延迟，都没有就是「正常」。
  assert.equal(responsePresetOf(0, null), 'normal')
  assert.equal(responsePresetOf(0, { mode: 'none' }), 'normal')
  assert.equal(responsePresetOf(3000, null), 'slow')
  assert.equal(responsePresetOf(3000, { mode: 'reset' }), 'reset')
  assert.equal(responsePresetOf(0, { mode: 'timeout', holdMs: 8000 }), 'timeout')

  assert.deepEqual(responsePresetPatch('normal'), { delayMs: 0, faultInjection: null })
  assert.deepEqual(responsePresetPatch('slow', { seconds: 2.5 }), { delayMs: 2500, faultInjection: null })
  assert.deepEqual(responsePresetPatch('timeout', { holdMs: 8000 }), { delayMs: 0, faultInjection: { mode: 'timeout', holdMs: 8000 } })
  // 断连没有「挂起时长」这个概念，别把上一档超时的数字留在请求里。
  assert.deepEqual(responsePresetPatch('reset', { holdMs: 8000 }), { delayMs: 0, faultInjection: { mode: 'reset', holdMs: null } })
  // 从「超时」切到「慢」：故障字段必须被清掉，否则界面上选了就等于没选。
  assert.deepEqual(responsePresetPatch('slow', { seconds: 3, holdMs: 15000 }), { delayMs: 3000, faultInjection: null })
  // 秒数越界按 0-60 收敛，非法值退回 0。
  assert.equal(responsePresetPatch('slow', { seconds: 999 }).delayMs, 60000)
  assert.equal(responsePresetPatch('slow', { seconds: 'abc' }).delayMs, 0)
  assert.equal(responsePresetPatch('unknown', { delayMs: 1234 }).faultInjection, null)
})

test('超时挂起时长与服务端同源，非法值在保存前就说清', () => {
  assert.equal(DEFAULT_FAULT_HOLD_MS, 15000)
  assert.equal(MIN_FAULT_HOLD_MS, 1000)
  assert.equal(MAX_FAULT_HOLD_MS, 60000)
  assert.equal(faultHoldMs(null), DEFAULT_FAULT_HOLD_MS)
  assert.equal(faultHoldMs({ mode: 'timeout' }), DEFAULT_FAULT_HOLD_MS)
  assert.equal(faultHoldMs({ mode: 'timeout', holdMs: 8000 }), 8000)

  assert.equal(faultInjectionError(null), '')
  assert.equal(faultInjectionError({ mode: 'none' }), '')
  assert.equal(faultInjectionError({ mode: 'reset' }), '')
  assert.equal(faultInjectionError({ mode: 'timeout', holdMs: 15000 }), '')
  assert.match(faultInjectionError({ mode: 'explode' }), /只支持/)
  assert.match(faultInjectionError({ mode: 'timeout', holdMs: 500 }), /1000-60000/)
  assert.match(faultInjectionError({ mode: 'timeout', holdMs: 70000 }), /1000-60000/)
  assert.match(faultInjectionError({ mode: 'timeout', holdMs: 'abc' }), /1000-60000/)

  // 一句话说明调用方会碰到什么，规则列表 / 批量向导 / Case 卡片共用同一措辞。
  assert.equal(describeFault(null), '')
  assert.equal(describeFault({ mode: 'none' }), '')
  assert.equal(describeFault({ mode: 'reset' }), '断连（立即中断连接，无完整响应）')
  assert.equal(describeFault({ mode: 'timeout', holdMs: 8000 }), '超时（挂起 8000 ms 后中断连接）')
})

test('单步故障三态：跟随 / 正常 / 超时断连，语义与服务端 normalizeForStep 对齐', () => {
  // 未设置（null）与陌生值都按「跟随整条规则」读，绝不悄悄变成正常或故障。
  assert.equal(stepFaultChoice({}), 'inherit')
  assert.equal(stepFaultChoice({ faultInjection: null }), 'inherit')
  assert.equal(stepFaultChoice({ faultInjection: { mode: '' } }), 'inherit')
  assert.equal(stepFaultChoice({ faultInjection: { mode: 'explode' } }), 'inherit')
  assert.equal(stepFaultChoice({ faultInjection: { mode: 'None' } }), 'none')
  assert.equal(stepFaultChoice({ faultInjection: { mode: 'timeout', holdMs: 2000 } }), 'timeout')
  assert.equal(stepFaultChoice({ faultInjection: { mode: 'reset' } }), 'reset')

  // 一次选择写回一个明确形态；inherit 清空字段，超时档把挂起时长收敛进合法区间。
  assert.equal(stepFaultPatch('inherit'), null)
  assert.deepEqual(stepFaultPatch('none'), { mode: 'none', holdMs: null })
  assert.deepEqual(stepFaultPatch('reset'), { mode: 'reset', holdMs: null })
  assert.deepEqual(stepFaultPatch('timeout', { holdMs: 8000 }), { mode: 'timeout', holdMs: 8000 })
  assert.deepEqual(stepFaultPatch('timeout', { holdMs: 100 }), { mode: 'timeout', holdMs: 1000 })
  assert.deepEqual(stepFaultPatch('timeout', { holdMs: 999999 }), { mode: 'timeout', holdMs: 60000 })

  // 校验：跟随与合法模式放行，非法模式与越界挂起时长点名到步。
  assert.equal(stepFaultError({}), '')
  assert.equal(stepFaultError({ faultInjection: { mode: 'none' } }), '')
  assert.equal(stepFaultError({ faultInjection: { mode: 'timeout', holdMs: 2000 } }), '')
  assert.match(stepFaultError({ faultInjection: { mode: 'explode' } }), /只支持/)
  assert.match(stepFaultError({ faultInjection: { mode: 'timeout', holdMs: 999 } }), /1000-60000/)

  // 序列整体校验把单步故障错误带上步号。
  assert.match(sequenceStepsError({
    mode: 'loop',
    steps: [
      { statusCode: 200, responseBody: '{}' },
      { statusCode: 200, responseBody: '{}', faultInjection: { mode: 'timeout', holdMs: 500 } }
    ]
  }), /第 2 步故障注入不合法/)
  assert.equal(sequenceStepsError({
    mode: 'loop',
    steps: [{ statusCode: 200, responseBody: '{}', faultInjection: { mode: 'reset' } }]
  }), '')
})
