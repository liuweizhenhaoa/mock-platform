import assert from 'node:assert/strict'
import { test } from 'vitest'
import { formatDate, formatDateTime, formatTime } from './time.js'

test('formats UTC instants in Asia/Shanghai', () => {
  assert.equal(formatDateTime('2026-12-08T10:11:12Z'), '2026/12/08 18:11:12')
  assert.equal(formatDate('2026-12-08T10:11:12Z'), '2026/12/08')
  assert.equal(formatTime('2026-12-08T10:11:12Z'), '18:11:12')
})

test('keeps +08:00 offsets unchanged', () => {
  assert.equal(formatDateTime('2026-12-10T19:00:05+08:00'), '2026/12/10 19:00:05')
})

test('handles midnight without rendering 24:00:00', () => {
  assert.equal(formatDateTime('2026-12-09T16:00:00Z'), '2026/12/10 00:00:00')
})

test('accepts Date instances', () => {
  assert.equal(formatDateTime(new Date('2026-12-08T10:11:12Z')), '2026/12/08 18:11:12')
})

test('returns fallback for empty or invalid input', () => {
  assert.equal(formatDateTime(null), '-')
  assert.equal(formatDateTime(''), '-')
  assert.equal(formatDateTime('not-a-date'), '-')
  assert.equal(formatDateTime(undefined, '暂无活动'), '暂无活动')
  assert.equal(formatDate('bad'), '-')
  assert.equal(formatTime('bad'), '-')
})
