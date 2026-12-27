import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  FAULT_SAMPLE_PATH,
  buildCurlCommand,
  buildFaultSampleRequest,
  faultBadgeTitle,
  faultBatchEnableConfirmText,
  faultEnableConfirmText,
  faultFromLog,
  faultFromSummary,
  faultSampleHint,
  faultSaveConfirmText,
  isFaultActive
} from './faultLog.js'
import {
  DEFAULT_FAULT_HOLD_MS,
  FAULT_MODES,
  MAX_FAULT_HOLD_MS,
  MIN_FAULT_HOLD_MS,
  RESPONSE_PRESETS,
  SEQUENCE_MODES,
  faultHoldMs,
  faultInjectionError,
  responsePresetOf,
  responsePresetPatch
} from './ruleFields.js'

const TIMEOUT_SUMMARY = '000 mock 故障注入「超时中断」：响应头已发出，响应体（18 字节）未返回，连接由服务端关闭，先挂起 15000 ms'
const RESET_SUMMARY = '000 mock 故障注入「连接断开」：响应头已发出，响应体（140 字节）未返回，连接由服务端关闭'

test('fault summaries parse into Chinese badge data', () => {
  const timeout = faultFromSummary(TIMEOUT_SUMMARY)
  assert.equal(timeout.mode, 'timeout')
  assert.equal(timeout.label, '超时')
  assert.equal(timeout.kind, '超时中断')
  assert.equal(timeout.holdMs, 15000)
  assert.equal(timeout.promisedBytes, 18)

  const reset = faultFromSummary(RESET_SUMMARY)
  assert.equal(reset.mode, 'reset')
  assert.equal(reset.label, '断连')
  assert.equal(reset.holdMs, 0)
  assert.equal(reset.promisedBytes, 140)
})

test('non-fault summaries never trigger the badge', () => {
  assert.equal(faultFromSummary('200 {"ok":true}'), null)
  assert.equal(faultFromSummary('404 NO_RULE'), null)
  assert.equal(faultFromSummary('000 别的解释文字'), null)
  assert.equal(faultFromSummary(''), null)
  assert.equal(faultFromSummary(null), null)
  assert.equal(faultFromLog(null), null)
  assert.equal(faultFromLog({ type: 'METHOD', responseSummary: TIMEOUT_SUMMARY }), null)
  assert.equal(faultFromLog({ type: 'HTTP' }), null)
  const row = faultFromLog({ type: 'HTTP', responseSummary: RESET_SUMMARY })
  assert.equal(row.label, '断连')
})

test('badge tooltip explains 000 in plain language', () => {
  const title = faultBadgeTitle(faultFromSummary(TIMEOUT_SUMMARY))
  assert.match(title, /超时中断/)
  assert.match(title, /先挂起 15000 ms/)
  assert.match(title, /响应体（18 字节）未返回/)
  assert.equal(faultBadgeTitle(null), '')
})

test('save confirmation only fires for active faults and says 收不到响应体', () => {
  assert.equal(isFaultActive(null), false)
  assert.equal(isFaultActive({ mode: 'none' }), false)
  assert.equal(isFaultActive({ mode: '' }), false)
  assert.equal(isFaultActive({ mode: 'timeout', holdMs: 1500 }), true)
  assert.equal(isFaultActive({ mode: 'reset' }), true)

  assert.equal(faultSaveConfirmText(null), '')
  assert.equal(faultSaveConfirmText({ mode: 'none' }), '')

  const timeoutText = faultSaveConfirmText({ mode: 'timeout', holdMs: 12000 }, '下单接口')
  assert.match(timeoutText, /「下单接口」/)
  assert.match(timeoutText, /收不到响应体/)
  assert.match(timeoutText, /挂起 12000 ms/)
  assert.match(timeoutText, /其他规则、未命中的请求不受影响/)

  const resetText = faultSaveConfirmText({ mode: 'reset' }, '')
  assert.match(resetText, /收不到响应体/)
  assert.match(resetText, /立即断开连接/)
  assert.ok(!resetText.includes('「」'))
})

test('the default hold shows up when the stored rule omits it', () => {
  const text = faultSaveConfirmText({ mode: 'timeout' }, 'x')
  assert.match(text, new RegExp(String(DEFAULT_FAULT_HOLD_MS)))
})

test('empty-state sample request is a brand-new clearly-named rule', () => {
  const payload = buildFaultSampleRequest({ environmentId: 42, mode: 'reset' })
  assert.equal(payload.path, FAULT_SAMPLE_PATH)
  assert.match(payload.name, /故障样例/)
  assert.match(payload.name, /删除/)
  assert.equal(payload.enabled, true)
  assert.equal(payload.permanent, true)
  assert.equal(payload.environmentId, 42)
  assert.deepEqual(payload.faultInjection, { mode: 'reset' })
  assert.equal(payload.delayMs, 0)
  assert.equal(isFaultActive(payload.faultInjection), true)

  const timeout = buildFaultSampleRequest({ mode: 'timeout' })
  assert.deepEqual(timeout.faultInjection, { mode: 'timeout', holdMs: DEFAULT_FAULT_HOLD_MS })
  assert.equal(timeout.environmentId, undefined)

  // 未知模式按最安全的立即断连处理，绝不会把非法值写进请求。
  const fallback = buildFaultSampleRequest({ mode: 'explode' })
  assert.equal(fallback.faultInjection.mode, 'reset')
  assert.ok(FAULT_MODES.includes(fallback.faultInjection.mode))
})

test('sample hint keeps the cleanup promise visible', () => {
  assert.match(faultSampleHint({ mode: 'reset' }, FAULT_SAMPLE_PATH), /一键删除/)
  assert.match(faultSampleHint({ mode: 'timeout', holdMs: DEFAULT_FAULT_HOLD_MS }, FAULT_SAMPLE_PATH), /收不到响应体|中断/)
  assert.ok(faultSampleHint(null, '').includes(FAULT_SAMPLE_PATH))
})

test('curl builder escapes quotes and omits body for GET', () => {
  const get = buildCurlCommand({
    method: 'get',
    url: 'http://127.0.0.1:8081/mock/DEMO/api/fault-sample?x=1',
    headersText: 'X-Mock-Env: dev\nAuthorization: Bearer eyJabc\n'
  })
  assert.match(get, /^curl -X GET 'http:\/\/127\.0\.0\.1:8081\/mock\/DEMO\/api\/fault-sample\?x=1'/)
  assert.match(get, /-H 'X-Mock-Env: dev'/)
  assert.match(get, /-H 'Authorization: Bearer eyJabc'/)
  assert.ok(!get.includes('--data-raw'))
  assert.ok(get.includes(' \\\n'))

  const post = buildCurlCommand({
    method: 'POST',
    url: 'http://h/mock/P/api/x',
    headersText: "Content-Type: application/json\nX-Note: it's fine",
    body: '{"a":1}'
  })
  assert.match(post, /-X POST/)
  assert.match(post, /-H 'X-Note: it'\\''s fine'/)
  assert.match(post, /--data-raw '\{"a":1\}'/)

  const head = buildCurlCommand({ method: 'HEAD', url: 'http://h/mock/P/x', body: 'ignored' })
  assert.ok(!head.includes('--data-raw'))
  assert.equal(buildCurlCommand({ url: '' }), '')
})

test('round-2 preset fields still agree with the sample payloads', () => {
  // 样例与向导、规则编辑器共用同一套故障口径：holdMs 在合法区间内。
  const timeout = buildFaultSampleRequest({ mode: 'timeout' })
  const hold = timeout.faultInjection.holdMs
  assert.ok(hold >= MIN_FAULT_HOLD_MS && hold <= MAX_FAULT_HOLD_MS)
  assert.equal(faultInjectionError(timeout.faultInjection), '')
  assert.equal(faultInjectionError({ mode: 'reset' }), '')
  assert.ok(RESPONSE_PRESETS.some((preset) => preset.value === 'timeout'))
  assert.ok(RESPONSE_PRESETS.some((preset) => preset.value === 'reset'))
  assert.deepEqual(SEQUENCE_MODES, ['last', 'loop', 'random'])
  assert.equal(responsePresetOf(0, timeout.faultInjection), 'timeout')
  assert.equal(responsePresetOf(0, { mode: 'reset' }), 'reset')
  assert.equal(responsePresetOf(800, null), 'slow')
  assert.equal(faultHoldMs({ mode: 'timeout' }), DEFAULT_FAULT_HOLD_MS)
  assert.equal(responsePresetPatch('timeout', { holdMs: 9000 }).delayMs, 0)
})

test('list-toggle enable confirm reuses the editor save wording logic', () => {
  // 与 faultSaveConfirmText 同一影响描述，只把落点换成「启用即刻生效」。
  const text = faultEnableConfirmText({ mode: 'reset' }, 'broken')
  assert.ok(text)
  assert.match(text, /「broken」的请求将收不到响应体/)
  assert.match(text, /启用后即刻生效，确认启用？/)
  assert.ok(!text.includes('确认按故障效果保存'))
  assert.equal(faultEnableConfirmText({ mode: 'none' }, 'x'), '')
  assert.equal(faultEnableConfirmText(null, 'x'), '')
  const timeout = faultEnableConfirmText({ mode: 'timeout', holdMs: 2000 }, 'slow-kill')
  assert.match(timeout, /先挂起 2000 ms/)
})

test('batch enable confirm names every fault rule in the batch', () => {
  assert.equal(faultBatchEnableConfirmText([]), '')
  assert.equal(faultBatchEnableConfirmText(null), '')
  const text = faultBatchEnableConfirmText([
    { id: 1, name: 'a-timeout', faultInjection: { mode: 'timeout' } },
    { id: 2, name: '', faultInjection: { mode: 'reset' } }
  ])
  assert.match(text, /本批 2 条规则带故障注入/)
  assert.match(text, /「a-timeout」、「#2」/)
  assert.match(text, /确认启用？/)
})
