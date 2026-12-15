import { test } from 'vitest'
import assert from 'node:assert/strict'
import { envSwitchTarget, pickScopedEnvironment, resolveSection } from './envRoute.js'

const scopedRulesRoute = {
  name: 'scoped-http-rules',
  params: { projectCode: 'trade', envCode: 'default' },
  meta: { scoped: true, section: 'http-rules' },
  query: { editRuleId: '147' },
  hash: ''
}

const environments = [
  { id: 2, code: 'default', isDefault: true },
  { id: 3, code: 'dev' }
]

test('switching environment rewrites the scoped URL and keeps the rule context', () => {
  const target = envSwitchTarget(scopedRulesRoute, 'trade', 'dev')
  assert.equal(target.path, '/p/trade/e/dev/http-rules')
  assert.equal(target.query.editRuleId, '147')
})

test('refreshing the rewritten URL resolves to dev instead of the remembered default', () => {
  const target = envSwitchTarget(scopedRulesRoute, 'trade', 'dev')
  const match = /^\/p\/([^/]+)\/e\/([^/]+)\//.exec(target.path)
  assert.deepEqual(match.slice(1), ['trade', 'dev'])
  // Simulate a reload while the stored preference is still the empty default environment:
  // the URL code must win, otherwise the page would fall back to default's 0 rules.
  const environment = pickScopedEnvironment(environments, match[2], 2)
  assert.equal(environment.id, 3)
})

test('an unscoped legacy page also moves to the scoped URL on environment switch', () => {
  const legacy = { name: 'http-rules', params: {}, meta: {}, query: { new: '1' }, hash: '' }
  const target = envSwitchTarget(legacy, 'trade', 'dev')
  assert.equal(target.path, '/p/trade/e/dev/http-rules')
  assert.equal(target.query.new, '1')
})

test('URLs without an environment code fall back to the remembered or default environment', () => {
  assert.equal(pickScopedEnvironment(environments, '', 3).code, 'dev')
  assert.equal(pickScopedEnvironment(environments, '', null).code, 'default')
  assert.equal(pickScopedEnvironment(environments, 'gone', 3), null)
})

test('global pages and unknown routes have no scoped target', () => {
  assert.equal(resolveSection({ name: 'projects', meta: { section: 'projects' } }), null)
  assert.equal(envSwitchTarget({ name: 'settings', meta: { section: 'settings' } }, 'trade', 'dev'), null)
})
