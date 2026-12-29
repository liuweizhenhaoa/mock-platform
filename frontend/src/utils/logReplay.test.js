import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  REPLAY_ACTION_LABEL,
  REPLAY_REASON_TITLE,
  describeReplayRow,
  hasReplayEntry,
  replayActionLabel,
  summarizeReplayResults
} from './logReplay.js'

test('replay entry labels tell the user what will actually happen', () => {
  assert.equal(replayActionLabel('http'), '一键重放')
  assert.equal(replayActionLabel('MQ'), '重新发布')
  assert.equal(replayActionLabel('METHOD'), '重新推演')
  assert.equal(replayActionLabel('CACHE'), '为何不能重放')
  assert.equal(replayActionLabel('CACHE', 'set user:1'), '为何不能重放')
  assert.equal(replayActionLabel('CACHE', 'get user:1'), '重放读取')
  assert.equal(replayActionLabel(undefined), '重放')
  assert.deepEqual(Object.keys(REPLAY_ACTION_LABEL).sort(), ['CACHE', 'HTTP', 'METHOD', 'MQ'])
  assert.ok(hasReplayEntry({ type: 'HTTP' }))
  assert.ok(hasReplayEntry({ type: 'method' }))
  assert.ok(!hasReplayEntry({ type: 'CACHE' }))
  assert.ok(!hasReplayEntry(null))
})

test('a CACHE get replay reads as a live re-read with the original result for comparison', () => {
  const hit = describeReplayRow({
    replayable: true,
    kind: 'CACHE',
    type: 'CACHE',
    action: 'get',
    key: 'order:1001',
    hit: true,
    originalResult: 'HIT',
    valuePreview: '{"amount":100}',
    expireAt: '2026-12-30T10:00:00Z',
    note: '已按当前环境把该 key 重新读取一次'
  })
  assert.equal(hit.outcome, 'hit')
  assert.equal(hit.tone, 'success')
  assert.match(hit.title, /重读/)
  assert.match(hit.title, /命中/)
  assert.equal(hit.cacheKey, 'order:1001')
  assert.ok(hit.lines.some((l) => l.label === '原始记录 → 现在' && l.value === 'HIT → HIT'))
  assert.ok(hit.lines.some((l) => l.label === '当前值' && l.value.includes('amount')))

  const expired = describeReplayRow({
    replayable: true,
    kind: 'CACHE',
    type: 'CACHE',
    action: 'get',
    key: 'session:7',
    hit: false,
    missReason: 'EXPIRED',
    originalResult: 'HIT',
    expireAt: '2026-12-29T10:00:00Z'
  })
  assert.equal(expired.outcome, 'miss')
  assert.match(expired.title, /已过期（TTL 效果看这里）/)
  assert.ok(expired.lines.some((l) => l.value === 'HIT → EXPIRED'))
})

test('a CACHE refusal keeps the key state lines and the workbench link', () => {
  const refused = describeReplayRow({
    replayable: false,
    type: 'CACHE',
    reasonCode: 'CACHE_WRITE_NOT_REPLAYABLE',
    reason: 'set 记录不能重放：日志里只存了值的文本摘要',
    advice: '在「缓存 Mock」工作台用原值重新 set',
    key: 'user:9',
    currentExists: true,
    currentValuePreview: '{"v":1}',
    currentExpireAt: '不过期'
  })
  assert.equal(refused.outcome, 'refused')
  assert.match(refused.title, /看现状去工作台/)
  assert.equal(refused.cacheKey, 'user:9')
  assert.ok(refused.lines.some((l) => l.label === 'key' && l.value === 'user:9'))
  assert.ok(refused.lines.some((l) => l.label === '缓存当前状态' && l.value.includes('有值')))
  const gone = describeReplayRow({
    replayable: false,
    type: 'CACHE',
    reasonCode: 'CACHE_UNKNOWN_TARGET',
    reason: '旧格式数据',
    advice: '直接搜 key'
  })
  assert.equal(gone.cacheKey, null)
  assert.ok(!gone.lines.some((l) => l.label === '缓存当前状态'))
})

test('a matched HTTP replay reads as a live chain hit with trace evidence', () => {
  const view = describeReplayRow({
    replayable: true,
    kind: 'HTTP',
    type: 'HTTP',
    status: 200,
    matched: true,
    ruleId: 42,
    traceId: 'T-1',
    bodyPreview: '{"order":"created"}',
    skippedMaskedHeaders: 1
  })
  assert.equal(view.outcome, 'hit')
  assert.equal(view.tone, 'success')
  assert.match(view.title, /真实调用链/)
  assert.equal(view.traceId, 'T-1')
  assert.ok(view.lines.some((l) => l.label === '命中规则' && l.value === '#42'))
  assert.ok(view.lines.some((l) => l.value.includes('*** 值不会重放')))
})

test('a fault-rule replay frames the truncated body as the expected effect', () => {
  const view = describeReplayRow({
    replayable: true,
    kind: 'HTTP',
    type: 'HTTP',
    status: 200,
    matched: true,
    ruleId: 7,
    traceId: 'T-2',
    note: '规则带故障注入（reset）：响应头已收到，响应体被服务端截断——这正是预期效果'
  })
  assert.match(view.title, /故障注入/)
  assert.match(view.title, /预期效果/)
  assert.equal(view.tone, 'success')
})

test('a transport-broken replay warns instead of pretending success', () => {
  const view = describeReplayRow({
    replayable: true,
    kind: 'HTTP',
    type: 'HTTP',
    failed: true,
    status: null,
    note: '本次重放未能拿到完整响应：Connection reset（若规则配置了超时/断连，这就是预期效果）'
  })
  assert.equal(view.outcome, 'transport')
  assert.equal(view.tone, 'warning')
  assert.match(view.title, /没拿到完整响应/)
})

test('an MQ replay reads as a republish with the hit rule name', () => {
  const hit = describeReplayRow({
    replayable: true,
    kind: 'MQ',
    type: 'MQ',
    matched: true,
    topicId: 5,
    topicName: 'orders',
    matchedRuleName: 'reply-1001',
    producedMessageId: 11,
    replies: [{ messageId: 12, content: '{"acked":true}' }]
  })
  assert.equal(hit.outcome, 'hit')
  assert.match(hit.title, /reply-1001/)
  assert.equal(hit.topicId, 5)
  assert.ok(hit.lines.some((l) => l.label === '回复消息' && l.value.includes('acked')))

  const miss = describeReplayRow({ replayable: true, kind: 'MQ', type: 'MQ', matched: false, replies: [] })
  assert.equal(miss.outcome, 'miss')
  assert.match(miss.title, /没有规则命中/)
})

test('a METHOD replay is labelled a dry run and carries candidates through', () => {
  const hit = describeReplayRow({
    replayable: true,
    kind: 'METHOD',
    type: 'METHOD',
    wouldMatch: true,
    matchedRuleId: 9,
    matchedRuleName: 'queryOrder [CONTAINS=1001]',
    returnJson: '{"status":"PAID"}',
    totalCandidates: 2,
    candidates: [{ ruleId: 9, ruleName: 'queryOrder [CONTAINS=1001]', matched: true, failedConditions: [] }],
    note: '这是基于当前规则的推演，不产生新日志'
  })
  assert.equal(hit.outcome, 'dry-hit')
  assert.match(hit.title, /推演/)
  assert.equal(hit.candidates.length, 1)

  const miss = describeReplayRow({
    replayable: true,
    kind: 'METHOD',
    type: 'METHOD',
    wouldMatch: false,
    missReason: 'NO_MATCH_NOW',
    hint: '该类名/方法名有规则，但按当前规则与参数没有命中（可能已停用、已过期或参数条件不符）',
    totalCandidates: 1,
    candidates: [{
      ruleId: 9,
      ruleName: 'queryOrder [NONE]',
      matched: false,
      failedConditions: [{ message: '规则已停用，不参与匹配' }]
    }]
  })
  assert.equal(miss.outcome, 'dry-miss')
  assert.ok(miss.lines.some((l) => l.value.includes('NO_MATCH_NOW')))
  assert.ok(miss.lines.some((l) => l.value.includes('已停用')))
})

test('refusals map every reason code to a plain-language title with advice', () => {
  for (const code of Object.keys(REPLAY_REASON_TITLE)) {
    const view = describeReplayRow({
      replayable: false,
      reasonCode: code,
      reason: '后端给出的原因',
      advice: '后端给出的下一步',
      type: 'MQ'
    })
    assert.equal(view.outcome, 'refused')
    assert.equal(view.tone, 'warning')
    assert.ok(view.title.length > 2)
    assert.ok(view.lines.some((l) => l.label === '原因' && l.value === '后端给出的原因'))
    assert.ok(view.lines.some((l) => l.label === '怎么办' && l.value === '后端给出的下一步'))
  }
  const unknown = describeReplayRow({ replayable: false, reasonCode: 'WHAT_EVER' })
  assert.equal(unknown.title, '这条记录无法重放')
})

test('batch stats keep replayed, refused and incomplete apart', () => {
  const stats = summarizeReplayResults([
    { replayable: true, kind: 'HTTP' },
    { replayable: true, kind: 'HTTP', failed: true },
    { replayable: true, kind: 'MQ' },
    { replayable: false, reasonCode: 'NO_TOPIC' },
    { replayable: false, reasonCode: 'LOG_NOT_VISIBLE' }
  ])
  assert.deepEqual(stats, { total: 5, replayed: 3, refused: 2, incomplete: 1 })
  assert.deepEqual(summarizeReplayResults(undefined), { total: 0, replayed: 0, refused: 0, incomplete: 0 })
})
