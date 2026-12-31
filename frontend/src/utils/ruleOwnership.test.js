import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  EXPIRY_WINDOW_OPTIONS,
  RULE_OWNER_MAX_LENGTH,
  expiryRemainingText,
  expiryStateMeta,
  normalizeRuleOwner,
  ownerSourceLabel,
  reminderOwnerGroups,
  reminderOwnerText,
  reminderSummaryText,
  ruleOwnerError
} from './ruleOwnership.js'

test('normalizeRuleOwner trims and treats blank as empty', () => {
  assert.equal(normalizeRuleOwner('  alice  '), 'alice')
  assert.equal(normalizeRuleOwner('   '), '')
  assert.equal(normalizeRuleOwner(null), '')
  assert.equal(normalizeRuleOwner(undefined), '')
  assert.equal(RULE_OWNER_MAX_LENGTH, 64)
})

test('ruleOwnerError accepts normal values and rejects long or control chars', () => {
  assert.equal(ruleOwnerError(''), '')
  assert.equal(ruleOwnerError('alice@example.com'), '')
  assert.equal(ruleOwnerError('x'.repeat(64)), '')
  assert.match(ruleOwnerError('x'.repeat(65)), /最多 64 个字符/)
  assert.match(ruleOwnerError('alice\nbob'), /换行或控制字符/)
})

test('ownerSourceLabel maps source codes with safe fallback', () => {
  assert.equal(ownerSourceLabel('RULE'), '规则责任人')
  assert.equal(ownerSourceLabel('ENVIRONMENT'), '环境责任人')
  assert.equal(ownerSourceLabel('PROJECT'), '项目负责人')
  assert.equal(ownerSourceLabel('NONE'), '未指定责任人')
  assert.equal(ownerSourceLabel(''), '未指定责任人')
  assert.equal(ownerSourceLabel('rule'), '规则责任人')
})

test('reminderOwnerText shows name and source, or fallback', () => {
  assert.equal(
    reminderOwnerText({ owner: 'alice', ownerSource: 'RULE' }),
    'alice（规则责任人）'
  )
  assert.equal(
    reminderOwnerText({ owner: 'local', ownerSource: 'ENVIRONMENT' }),
    'local（环境责任人）'
  )
  assert.equal(reminderOwnerText({ owner: null, ownerSource: 'NONE' }), '未指定责任人')
  assert.equal(reminderOwnerText(null), '未指定责任人')
})

test('expiryStateMeta labels expired and upcoming', () => {
  assert.deepEqual(expiryStateMeta('EXPIRED'), { label: '已过期', tone: 'danger' })
  assert.deepEqual(expiryStateMeta('UPCOMING'), { label: '即将到期', tone: 'warn' })
  assert.deepEqual(expiryStateMeta(undefined), { label: '即将到期', tone: 'warn' })
})

test('expiryRemainingText covers minutes, hours, days and expired', () => {
  const now = Date.parse('2026-12-31T10:00:00Z')
  assert.equal(expiryRemainingText({ expiresAt: '2026-12-31T09:30:00Z' }, now), '已过期 30 分钟')
  assert.equal(expiryRemainingText({ expiresAt: '2026-12-31T09:59:30Z' }, now), '已过期 1 分钟')
  assert.equal(expiryRemainingText({ expiresAt: '2026-12-31T13:00:00Z' }, now), '剩 3 小时')
  assert.equal(expiryRemainingText({ expiresAt: '2027-01-01T15:00:00Z' }, now), '剩 29 小时')
  assert.equal(expiryRemainingText({ expiresAt: '2027-01-02T15:00:00Z' }, now), '剩 2 天 5 小时')
  assert.equal(expiryRemainingText({ expiresAt: '2027-01-02T10:00:00Z' }, now), '剩 2 天')
  assert.equal(expiryRemainingText({ expiresAt: null }, now), '-')
  assert.equal(expiryRemainingText({ expiresAt: 'not-a-date' }, now), '-')
})

test('reminderSummaryText formats counts and optional ownerless note', () => {
  assert.equal(
    reminderSummaryText({ total: 3, expired: 1, upcoming: 2, withoutOwner: 0 }),
    '共 3 条 · 已过期 1 · 即将到期 2'
  )
  assert.equal(
    reminderSummaryText({ total: 2, expired: 0, upcoming: 2, withoutOwner: 1 }),
    '共 2 条 · 已过期 0 · 即将到期 2 · 未指定责任人 1'
  )
  assert.equal(reminderSummaryText(null), '')
})

test('reminderOwnerGroups labels groups and falls back for missing owner', () => {
  const groups = reminderOwnerGroups({
    byOwner: [
      { owner: 'alice', ownerSource: 'RULE', total: 1, expired: 0, upcoming: 1, ruleIds: [4] },
      { ownerSource: 'NONE', total: 1, expired: 1, upcoming: 0, ruleIds: [3] }
    ]
  })
  assert.equal(groups.length, 2)
  assert.equal(groups[0].displayName, 'alice')
  assert.equal(groups[0].sourceLabel, '规则责任人')
  assert.equal(groups[1].displayName, '未指定责任人')
  assert.equal(groups[1].sourceLabel, '未指定责任人')
  assert.deepEqual(groups[1].ruleIds, [3])
  assert.deepEqual(reminderOwnerGroups(null), [])
})

test('EXPIRY_WINDOW_OPTIONS offers 1/7/30 days', () => {
  assert.deepEqual(EXPIRY_WINDOW_OPTIONS.map((option) => option.value), [1, 7, 30])
})
