import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  barHeight,
  bucketLabel,
  bucketTooltip,
  normalizeTrend,
  trendTotalsText
} from './hitTrend.js'

test('normalizeTrend keeps the zero-filled series and sanitizes counts', () => {
  const trend = normalizeTrend({
    granularity: 'hour',
    bucketMinutes: 60,
    rulesConsidered: 3,
    pathsConsidered: 2,
    buckets: [
      { t: '2026-12-28T01:00:00Z', hits: 2, misses: 0, faults: 0 },
      { t: '2026-12-28T02:00:00Z', hits: 1, misses: 3, faults: 1 },
      { t: '2026-12-28T03:00:00Z', hits: null, misses: undefined, faults: -4 }
    ],
    totals: { hits: 3, misses: 3, faults: 1 }
  })
  assert.equal(trend.granularity, 'hour')
  assert.equal(trend.bucketMinutes, 60)
  assert.equal(trend.empty, false)
  assert.equal(trend.rulesConsidered, 3)
  assert.equal(trend.pathsConsidered, 2)
  assert.deepEqual(trend.totals, { hits: 3, misses: 3, faults: 1 })
  assert.equal(trend.peak, 3)
  assert.equal(trend.bars.length, 3)
  assert.deepEqual(trend.bars[2], {
    t: '2026-12-28T03:00:00Z',
    label: trend.bars[2].label,
    hits: 0,
    misses: 0,
    faults: 0
  })
  assert.match(trend.bars[0].label, /^\d{2}:\d{2}$/)
})

test('a missing or silent read folds into an empty series instead of fake zeros', () => {
  assert.equal(normalizeTrend(null).empty, true)
  assert.equal(normalizeTrend({}).empty, true)
  assert.deepEqual(normalizeTrend(null).bars, [])
  const quiet = normalizeTrend({
    buckets: [{ t: '2026-12-28T01:00:00Z', hits: 0, misses: 0, faults: 0 }],
    totals: {}
  })
  assert.equal(quiet.empty, true)
  assert.deepEqual(quiet.totals, { hits: 0, misses: 0, faults: 0 })
  assert.equal(quiet.granularity, 'hour')
  assert.equal(quiet.bucketMinutes, 60)
})

test('bucketLabel renders local wall-clock time per granularity', () => {
  const iso = '2026-12-28T16:35:00Z'
  const date = new Date(iso)
  const pad = (value) => String(value).padStart(2, '0')
  assert.equal(bucketLabel(iso, 'hour'), `${pad(date.getHours())}:00`)
  assert.equal(bucketLabel(iso, 'minute'), `${pad(date.getHours())}:${pad(date.getMinutes())}`)
  assert.equal(bucketLabel('', 'hour'), '')
  assert.equal(bucketLabel('not-a-time', 'minute'), '')
})

test('trendTotalsText says hits, misses and the fault subset in plain Chinese', () => {
  const loud = normalizeTrend({
    buckets: [{ t: '2026-12-28T01:00:00Z', hits: 5, misses: 3, faults: 1 }],
    totals: { hits: 5, misses: 3, faults: 1 }
  })
  assert.equal(trendTotalsText(loud), '近 24h 5 次命中 · 3 次没命中 · 其中 1 次被故障注入')
  assert.equal(trendTotalsText(loud, '近 6h'), '近 6h 5 次命中 · 3 次没命中 · 其中 1 次被故障注入')
  const hitsOnly = normalizeTrend({
    buckets: [{ t: '2026-12-28T01:00:00Z', hits: 4 }],
    totals: { hits: 4 }
  })
  assert.equal(trendTotalsText(hitsOnly), '近 24h 4 次命中')
  assert.equal(trendTotalsText(normalizeTrend(null)), '近 24h 无流量')
})

test('barHeight normalizes to the peak but keeps tiny buckets visible', () => {
  assert.equal(barHeight(0, 5), 0)
  assert.equal(barHeight(5, 5), 92)
  assert.equal(barHeight(1, 5), 18)
  assert.equal(barHeight(1, 100), 4)
  assert.equal(barHeight(3, 0), 0)
})

test('bucketTooltip reads like the totals line, bucket by bucket', () => {
  assert.equal(
    bucketTooltip({ label: '16:00', hits: 2, misses: 3, faults: 1 }),
    '16:00 · 2 次命中 · 3 次没命中 · 1 次被故障注入'
  )
  assert.equal(bucketTooltip({ label: '17:00', hits: 0, misses: 0, faults: 0 }), '17:00 · 0 次命中')
})
