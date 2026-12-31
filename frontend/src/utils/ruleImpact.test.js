import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  competitorRows,
  impactNextActiveText,
  impactRiskMeta,
  impactRuleLine,
  impactTrafficText,
  impactWindowLabel,
  recentHitRows,
  scenarioRows
} from './ruleImpact.js'

test('impactRiskMeta maps server risk levels and respects server label', () => {
  assert.deepEqual(impactRiskMeta('HIGH', '影响较高'), {
    level: 'HIGH', tone: 'danger', label: '影响较高'
  })
  assert.equal(impactRiskMeta('MEDIUM').tone, 'warn')
  assert.equal(impactRiskMeta('LOW').tone, 'info')
  assert.equal(impactRiskMeta('NONE').tone, 'neutral')
  assert.equal(impactRiskMeta('', '').label, '未知')
  assert.equal(impactRiskMeta('high').tone, 'danger')
})

test('impactWindowLabel reads preset windows', () => {
  assert.equal(impactWindowLabel(1), '近 1 小时')
  assert.equal(impactWindowLabel(24), '近 24 小时')
  assert.equal(impactWindowLabel(168), '近 7 天')
  assert.equal(impactWindowLabel(6), '近 6 小时')
})

test('impactRuleLine describes rule state for active / disabled / expired', () => {
  const active = impactRuleLine({
    method: 'GET', path: '/pay', environment: 'default', active: true, enabled: true
  })
  assert.equal(active.stateText, '当前生效')
  assert.equal(active.stateTone, 'ok')
  assert.equal(active.environment, '环境 default')
  const disabled = impactRuleLine({ path: '/pay', enabled: false, active: false })
  assert.equal(disabled.stateText, '已停用')
  const expired = impactRuleLine({
    path: '/pay', enabled: true, active: false, expiresAt: '2026-12-30T00:00:00Z'
  })
  assert.equal(expired.stateText, '已过期')
  assert.equal(impactRuleLine(null).stateText, '')
})

test('impactTrafficText includes fault hits and last hit time', () => {
  const text = impactTrafficText({
    traffic: { windowHours: 24, hits: 3, faultHits: 1, lastHitAt: '2026-12-31T06:30:00Z' }
  })
  assert.match(text, /近 24 小时命中 3 次/)
  assert.match(text, /其中故障注入 1 次/)
  assert.match(text, /最近命中 2026\/12\/31 14:30:00/)
  assert.equal(impactTrafficText({ traffic: { windowHours: 1, hits: 0 } }), '近 1 小时命中 0 次')
  assert.equal(impactTrafficText(null), '')
})

test('competitorRows labels precedence and handover candidates', () => {
  const rows = competitorRows({
    nextActive: { ruleId: 2, ruleName: 'fallback', priority: 5 },
    competitors: [
      { ruleId: 1, ruleName: 'disabled-high', priority: 20, enabled: false, active: false, evaluatedBefore: false },
      { ruleId: 3, ruleName: 'higher', priority: 30, enabled: true, active: true, evaluatedBefore: true },
      { ruleId: 2, ruleName: 'fallback', priority: 5, enabled: true, active: true, evaluatedBefore: false },
      { ruleId: 4, ruleName: 'low', priority: 1, enabled: true, active: true, evaluatedBefore: false }
    ]
  })
  assert.deepEqual(rows.map((row) => row.relation), ['已停用', '先于它匹配', '停用后接管', '排在后面'])
  assert.deepEqual(rows.map((row) => row.tone), ['neutral', 'warn', 'accent', 'neutral'])
  assert.equal(rows[1].ruleName, 'higher')
  assert.deepEqual(competitorRows(null), [])
})

test('competitorRows falls back to rule id when name is missing and handles no nextActive', () => {
  const rows = competitorRows({
    nextActive: null,
    competitors: [{ ruleId: 7, ruleName: '', priority: 0, enabled: true, active: true }]
  })
  assert.equal(rows[0].ruleName, '规则 #7')
  assert.equal(rows[0].relation, '排在后面')
})

test('scenarioRows marks the currently active scenario', () => {
  const rows = scenarioRows({
    scenarios: [
      { id: 1, name: '支付降级', current: true, description: 'desc' },
      { id: 2, name: '回归', current: false }
    ]
  })
  assert.deepEqual(rows.map((row) => [row.tag, row.tone]), [['当前生效', 'ok'], ['未激活', 'neutral']])
  assert.equal(rows[0].description, 'desc')
  assert.deepEqual(scenarioRows({}), [])
})

test('recentHitRows formats request line and trace id', () => {
  const rows = recentHitRows({
    traffic: {
      recent: [{
        logId: 9, traceId: 'trace-1', createdAt: '2026-12-31T06:30:00Z',
        method: 'GET', path: '/pay', query: 'a=1', responseSummary: 'HTTP 200'
      }, { logId: 10, method: 'POST', path: '/pay', query: null }]
    }
  })
  assert.equal(rows.length, 2)
  assert.equal(rows[0].requestText, 'GET /pay?a=1')
  assert.equal(rows[0].timeText, '2026/12/31 14:30:00')
  assert.equal(rows[0].responseSummary, 'HTTP 200')
  assert.equal(rows[1].requestText, 'POST /pay')
  assert.equal(rows[1].timeText, '-')
  assert.deepEqual(recentHitRows(null), [])
})

test('impactNextActiveText names the takeover rule or falls back to real service', () => {
  assert.equal(
    impactNextActiveText({ nextActive: { ruleId: 5, ruleName: '兜底' } }),
    '停用后由 #5「兜底」接管'
  )
  assert.match(impactNextActiveText({ nextActive: null }), /回落真实服务/)
  assert.match(impactNextActiveText(null), /回落真实服务/)
})
