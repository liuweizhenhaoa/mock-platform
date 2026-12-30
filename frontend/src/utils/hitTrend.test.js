import assert from 'node:assert/strict'
import { test } from 'vitest'
import {
  GRANULARITY_LABELS,
  TREND_WINDOWS,
  barHeight,
  bucketLabel,
  bucketTooltip,
  normalizeTrend,
  toOverviewBuckets,
  trendWindow,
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

test('the window presets ladder minute → hour → day and map onto the endpoint params', () => {
  assert.deepEqual(TREND_WINDOWS.map((win) => win.key), ['60m', '6h', '24h', '7d', '30d'])
  assert.equal(trendWindow('7d').granularity, 'day')
  assert.equal(trendWindow('7d').hours, 168)
  assert.equal(trendWindow('30d').hours, 720)
  assert.equal(trendWindow('60m').granularity, 'minute')
  assert.equal(trendWindow('60m').hours, null)
  assert.equal(trendWindow('nope').key, '24h', '未知档位落回 24 小时')
  assert.equal(GRANULARITY_LABELS.day, '天')
})

test('day granularity survives normalization and labels buckets with local dates', () => {
  const trend = normalizeTrend({
    granularity: 'day',
    bucketCount: 7,
    buckets: [
      { t: '2026-12-27T00:00:00Z', hits: 3, misses: 1, faults: 1 },
      { t: '2026-12-28T00:00:00Z', hits: 5, misses: 0, faults: 0 }
    ],
    totals: { hits: 8, misses: 1, faults: 1 }
  })
  assert.equal(trend.granularity, 'day')
  assert.equal(trend.bucketMinutes, 1440, '服务端漏字段时按天粒度兜底')
  const local = new Date('2026-12-28T00:00:00Z')
  assert.equal(trend.bars[1].label, `${local.getMonth() + 1}-${local.getDate()}`)
  assert.match(trend.bars[0].label, /^\d{1,2}-\d{1,2}$/)
})

test('unknown or legacy granularity values fold back to hour instead of blanking the chart', () => {
  const legacy = normalizeTrend({
    granularity: 'week',
    buckets: [{ t: '2026-12-28T01:00:00Z', hits: 1 }],
    totals: { hits: 1 }
  })
  assert.equal(legacy.granularity, 'hour')
  assert.equal(legacy.bucketMinutes, 60)
  assert.equal(legacy.empty, false)
})

test('toOverviewBuckets maps hour-granularity rows into overview bars without inventing numbers', () => {
  const trend = normalizeTrend({
    granularity: 'hour',
    buckets: [
      { t: '2026-12-28T05:00:00Z', hits: 8, misses: 2, faults: 3 },
      { t: '2026-12-28T06:00:00Z', hits: 0, misses: 0 },
      { t: '2026-12-28T07:00:00Z', hits: 1, misses: 0 }
    ],
    totals: { hits: 9, misses: 2, faults: 3 }
  })
  const rows = toOverviewBuckets(trend)
  assert.equal(rows.length, 3)
  const date = new Date('2026-12-28T05:00:00Z')
  const hh = String(date.getHours()).padStart(2, '0')
  assert.equal(rows[0].key, '2026-12-28T05:00:00Z')
  assert.equal(rows[0].hit, 8)
  assert.equal(rows[0].miss, 2)
  assert.equal(rows[0].total, 10)
  assert.equal(rows[0].rate, 80)
  assert.equal(rows[0].fault, 3, '故障注入是命中的子集，原样透传给 tooltip/aria')
  assert.ok(rows[0].fullLabel.includes(`${date.getMonth() + 1} 月 ${date.getDate()} 日`))
  assert.ok(rows[0].fullLabel.endsWith(`${hh}:00`), '小时档 fullLabel 用本地时区的小时')
  assert.equal(rows[0].axisLabel, `${hh}时`, 'index 0 是刻度柱')
  assert.equal(rows[1].axisLabel, '', '中间柱不挤轴标签')
  assert.match(rows[2].axisLabel, /^\d{2}时$/, '最后一柱必有刻度')
  assert.equal(rows[0].heightPct, 100, '峰值柱归一到 100%')
  assert.equal(rows[1].heightPct, 0, '空柱没有高度')
  assert.equal(rows[1].rate, null, '空柱不编命中率')
  assert.equal(rows[2].heightPct, 10)
})

test('day-granularity rows label every bar with its local calendar day and no hour', () => {
  const trend = normalizeTrend({
    granularity: 'day',
    buckets: [
      { t: '2026-12-27T00:00:00Z', hits: 4, misses: 1 },
      { t: '2026-12-28T00:00:00Z', hits: 2, misses: 0 }
    ],
    totals: { hits: 6, misses: 1 }
  })
  const rows = toOverviewBuckets(trend)
  const d = new Date('2026-12-28T00:00:00Z')
  assert.equal(rows[1].hourly, false)
  assert.equal(rows[1].axisLabel, `${d.getMonth() + 1}-${String(d.getDate()).padStart(2, '0')}`)
  assert.ok(rows[0].fullLabel.includes('月'), '日档 fullLabel 也带月日')
  assert.ok(!rows[0].fullLabel.includes(':00'), '日档标签不应混入小时')
})

test('toOverviewBuckets reads an unread trend as an empty series instead of throwing', () => {
  assert.deepEqual(toOverviewBuckets(normalizeTrend(null)), [])
})
