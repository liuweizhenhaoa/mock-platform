import { test } from 'vitest'
import assert from 'node:assert/strict'
import {
  isTemplateRule,
  matchOrderPreview,
  mockPathMatches,
  pathPatternsOverlap,
  shadowPreview
} from './rulePrecedence.js'

test('mockPathMatches mirrors the server wildcard rules', () => {
  assert.equal(mockPathMatches('/pay', '/pay'), true)
  assert.equal(mockPathMatches('/api/*/detail', '/api/42/detail'), true)
  assert.equal(mockPathMatches('/api/{id}', '/api/42'), true)
  assert.equal(mockPathMatches('/templates/**', '/templates/a/b'), true)
  assert.equal(mockPathMatches('/pay', '/refund'), false)
})

test('pathPatternsOverlap detects shared concrete requests', () => {
  assert.equal(pathPatternsOverlap('/pay', '/pay'), true)
  assert.equal(pathPatternsOverlap('/api/*/detail', '/api/{id}/detail'), true)
  assert.equal(pathPatternsOverlap('/pay', '/refund'), false)
  assert.equal(pathPatternsOverlap('/templates/**', '/pay'), false)
})

test('shadowPreview only warns about lower-priority rules on the same route', () => {
  const rules = [
    { id: 1, name: 'base', method: 'POST', path: '/pay', priority: 0, enabled: true },
    { id: 2, name: 'other path', method: 'POST', path: '/refund', priority: 0, enabled: true },
    { id: 3, name: 'higher', method: 'POST', path: '/pay', priority: 300, enabled: true },
    { id: 4, name: 'disabled', method: 'POST', path: '/pay', priority: 0, enabled: false }
  ]
  const candidate = { id: 9, name: 'scenario', method: 'POST', path: '/pay', priority: 200 }
  assert.deepEqual(shadowPreview(candidate, rules).map((rule) => rule.id), [1])
})

test('matchOrderPreview sorts by priority and flags the edited rule', () => {
  const rules = [
    { id: 1, name: 'base', method: 'POST', path: '/pay', priority: 0, enabled: true },
    { id: 3, name: 'scenario', method: 'POST', path: '/pay', priority: 100, enabled: true }
  ]
  const preview = matchOrderPreview(
    { id: 3, name: 'scenario', method: 'POST', path: '/pay', priority: 100 },
    rules
  )
  assert.deepEqual(preview.map((item) => item.id), [3, 1])
  assert.equal(preview[0].isCandidate, true)
})

test('isTemplateRule separates disabled template rows from ordinary disabled rules', () => {
  assert.equal(isTemplateRule({ id: 72, name: '模板', path: '/templates/users', enabled: false }), true)
  assert.equal(isTemplateRule({ id: 73, name: '用户模板', path: '/users', enabled: false }), true)
  assert.equal(isTemplateRule({ id: 74, name: 'old', path: '/pay', enabled: false }), false)
  assert.equal(isTemplateRule({ id: 75, name: '模板', path: '/templates/x', enabled: true }), false)
})
