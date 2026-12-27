/**
 * Pure helpers for the 「时间趋势」 panels (round 5). The component only paints what these return,
 * so the bucket semantics (zero-fill, label formatting, honest totals line) are testable without a
 * browser, and the chart can never claim something the endpoint did not say.
 */

/** Parse `GET /http-rules/hit-trend` into render-safe bars; a missing read yields an empty series. */
export function normalizeTrend(data) {
  const rows = Array.isArray(data?.buckets) ? data.buckets : []
  const granularity = data?.granularity === 'minute' ? 'minute' : 'hour'
  const bars = rows.map((row) => ({
    t: String(row?.t || ''),
    label: bucketLabel(row?.t, granularity),
    hits: nonNegative(row?.hits),
    misses: nonNegative(row?.misses),
    faults: nonNegative(row?.faults)
  }))
  const peak = Math.max(0, ...bars.map((bar) => Math.max(bar.hits, bar.misses)))
  return {
    granularity,
    bucketMinutes: Number(data?.bucketMinutes) || (granularity === 'minute' ? 1 : 60),
    bars,
    totals: {
      hits: nonNegative(data?.totals?.hits),
      misses: nonNegative(data?.totals?.misses),
      faults: nonNegative(data?.totals?.faults)
    },
    peak,
    rulesConsidered: nonNegative(data?.rulesConsidered),
    pathsConsidered: nonNegative(data?.pathsConsidered),
    empty: bars.length === 0
      || bars.every((bar) => !bar.hits && !bar.misses && !bar.faults)
  }
}

/** 桶标签用本地时间显示（后端桶按 UTC 对齐，人看的是自己时区的几点）。 */
export function bucketLabel(iso, granularity = 'hour') {
  const stamp = Date.parse(iso || '')
  if (!Number.isFinite(stamp)) return ''
  const date = new Date(stamp)
  const hh = String(date.getHours()).padStart(2, '0')
  const mm = String(date.getMinutes()).padStart(2, '0')
  return granularity === 'minute' ? `${hh}:${mm}` : `${hh}:00`
}

/**
 * The one honest sentence above the chart. 故障注入 ⊂ 命中（同一根柱子上叠一段），所以文案明说
 * 「其中」，避免有人把三个数加总当成总请求量。
 */
export function trendTotalsText(trend, windowLabel = '近 24h') {
  const { hits, misses, faults } = trend.totals
  if (!hits && !misses) return `${windowLabel} 无流量`
  const parts = [`${hits} 次命中`]
  if (misses) parts.push(`${misses} 次没命中`)
  if (faults) parts.push(`其中 ${faults} 次被故障注入`)
  return `${windowLabel} ${parts.join(' · ')}`
}

/** 桶高的百分比：峰值归一到 92%，留一点顶边让 tooltip 可读。 */
export function barHeight(count, peak) {
  if (!peak || !count) return 0
  return Math.max(4, Math.round((count / peak) * 92))
}

/** 悬停 tooltip 的说人话版本。 */
export function bucketTooltip(bar) {
  const parts = [`${bar.label}`, `${bar.hits} 次命中`]
  if (bar.misses) parts.push(`${bar.misses} 次没命中`)
  if (bar.faults) parts.push(`${bar.faults} 次被故障注入`)
  return parts.join(' · ')
}

function nonNegative(value) {
  const num = Number(value)
  return Number.isFinite(num) && num > 0 ? Math.round(num) : 0
}
