/**
 * Shared cache page helpers: keyword filtering and TTL backfill.
 *
 * Keeping the filtering rule in one place lets the list and the
 * "would this search hide the dirty entry?" guard stay in sync.
 */

export function cacheEntryMatchesKeyword(row, keyword) {
  if (!row) return false
  const value = String(keyword ?? '').trim().toLowerCase()
  if (!value) return true
  return [row.cacheKey, row.value].some((item) => String(item || '').toLowerCase().includes(value))
}

export function filterCacheEntries(rows, keyword) {
  const list = rows || []
  return list.filter((row) => cacheEntryMatchesKeyword(row, keyword))
}

export function cacheFilterHidesDirtyEntry({ entry, dirty, nextKeyword }) {
  if (!dirty || !entry) return false
  return !cacheEntryMatchesKeyword(entry, nextKeyword)
}

/**
 * Convert an absolute expiry instant into a positive TTL (seconds, rounded up)
 * so re-saving an expiring key never silently turns it into a permanent one.
 * Keys without an expiry (or with an unparseable one) use 0 = never expires.
 */
export function backfillTtlSeconds(expireAt, now = Date.now()) {
  if (expireAt === null || expireAt === undefined || expireAt === '') return 0
  const expiresAt = new Date(expireAt).getTime()
  if (!Number.isFinite(expiresAt)) return 0
  return Math.max(1, Math.ceil((expiresAt - now) / 1000))
}
