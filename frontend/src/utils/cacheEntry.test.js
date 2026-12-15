import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  backfillTtlSeconds,
  cacheEntryMatchesKeyword,
  cacheFilterHidesDirtyEntry,
  filterCacheEntries
} from './cacheEntry.js'

const rows = [
  { cacheKey: 'r18-alpha', value: 'alpha-original' },
  { cacheKey: 'r18-beta', value: 'beta-original' }
]

test('cache keyword filter matches cacheKey and value case-insensitively', () => {
  assert.equal(cacheEntryMatchesKeyword(rows[0], ''), true)
  assert.equal(cacheEntryMatchesKeyword(rows[0], '  '), true)
  assert.equal(cacheEntryMatchesKeyword(rows[0], 'R18-ALPHA'), true)
  assert.equal(cacheEntryMatchesKeyword(rows[0], 'beta'), false)
  assert.equal(cacheEntryMatchesKeyword(null, ''), false)
  assert.deepEqual(filterCacheEntries(rows, 'beta').map((row) => row.cacheKey), ['r18-beta'])
  assert.equal(filterCacheEntries(rows, 'zzz').length, 0)
})

test('search only prompts when a dirty entry would be hidden', () => {
  assert.equal(cacheFilterHidesDirtyEntry({
    entry: rows[0],
    dirty: true,
    nextKeyword: 'r18'
  }), false)
  assert.equal(cacheFilterHidesDirtyEntry({
    entry: rows[0],
    dirty: true,
    nextKeyword: 'r18-beta'
  }), true)
  assert.equal(cacheFilterHidesDirtyEntry({
    entry: rows[0],
    dirty: false,
    nextKeyword: 'r18-beta'
  }), false)
  assert.equal(cacheFilterHidesDirtyEntry({
    entry: null,
    dirty: true,
    nextKeyword: 'r18-beta'
  }), false)
})

test('backfillTtlSeconds rounds remaining time up and never returns 0 for an expiring key', () => {
  const now = Date.parse('2026-12-15T04:00:00+08:00')
  assert.equal(backfillTtlSeconds('2026-12-15T04:30:00+08:00', now), 1800)
  assert.equal(backfillTtlSeconds('2026-12-15T04:00:01.001+08:00', now), 2)
  assert.equal(backfillTtlSeconds('2026-12-15T03:59:59+08:00', now), 1)
  assert.equal(backfillTtlSeconds('2026-12-15T04:00:00+08:00', now), 1)
  assert.equal(backfillTtlSeconds(null, now), 0)
  assert.equal(backfillTtlSeconds('', now), 0)
  assert.equal(backfillTtlSeconds('not-a-date', now), 0)
})
