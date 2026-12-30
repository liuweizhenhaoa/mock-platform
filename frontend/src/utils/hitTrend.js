/**
 * Pure helpers for the 「时间趋势」 panels (round 5). The component only paints what these return,
 * so the bucket semantics (zero-fill, label formatting, honest totals line) are testable without a
 * browser, and the chart can never claim something the endpoint did not say.
 */

/**
 * 趋势弹窗的档位预设：一分钟 → 小时 → 自然日逐级放大，弹窗按 key 换档。
 * `hours` 直接喂给端点的 hours 参数（天档按 ceil(hours/24) 出柱）。
 */
export const TREND_WINDOWS = [
  { key: '60m', label: '近 1 小时', granularity: 'minute', hours: null },
  { key: '6h', label: '近 6 小时', granularity: 'hour', hours: 6 },
  { key: '24h', label: '近 24 小时', granularity: 'hour', hours: 24 },
  { key: '7d', label: '近 7 天', granularity: 'day', hours: 168 },
  { key: '30d', label: '近 30 天', granularity: 'day', hours: 720 }
]

const BUCKET_MINUTES = { minute: 1, hour: 60, day: 1440 }

export function trendWindow(key) {
  return TREND_WINDOWS.find((win) => win.key === key) || TREND_WINDOWS[2]
}

/** Parse `GET /http-rules/hit-trend` into render-safe bars; a missing read yields an empty series. */
export function normalizeTrend(data) {
  const rows = Array.isArray(data?.buckets) ? data.buckets : []
  const granularity = ['minute', 'hour', 'day'].includes(data?.granularity) ? data.granularity : 'hour'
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
    bucketMinutes: Number(data?.bucketMinutes) || BUCKET_MINUTES[granularity],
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

/** 桶标签用本地时间显示（后端桶按 UTC 对齐，人看的是自己时区的几点/哪一天）。 */
export function bucketLabel(iso, granularity = 'hour') {
  const stamp = Date.parse(iso || '')
  if (!Number.isFinite(stamp)) return ''
  const date = new Date(stamp)
  const hh = String(date.getHours()).padStart(2, '0')
  const mm = String(date.getMinutes()).padStart(2, '0')
  if (granularity === 'minute') return `${hh}:${mm}`
  if (granularity === 'day') return `${date.getMonth() + 1}-${date.getDate()}`
  return `${hh}:00`
}

/** 弹窗脚注里的粒度中文。 */
export const GRANULARITY_LABELS = { minute: '分钟', hour: '小时', day: '天' }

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

/**
 * Overview「调用趋势」专用行形态：把 normalizeTrend 的结果换成总览图的柱（hit/miss/total/rate/
 * fullLabel/axisLabel/heightPct…）。数据全部来自 hit-trend 端点，不再有「拉最近 200 条日志
 * 客户端分桶」的截断口径；故障注入是命中的子集，这里只在 tooltip/aria 里追加一行，柱高仍按
 * 调用总数归一。小时档沿用「每 4 根一刻度、末柱必显」的旧轴标签节奏，日档每柱都标日期。
 */
export function toOverviewBuckets(trend) {
  const hourly = trend.granularity === 'hour'
  const last = trend.bars.length - 1
  const rows = trend.bars.map((bar, index) => {
    const date = new Date(bar.t)
    const valid = Number.isFinite(date.getTime())
    const hh = valid ? String(date.getHours()).padStart(2, '0') : ''
    const monthDay = valid ? `${date.getMonth() + 1} 月 ${date.getDate()} 日` : bar.label
    const total = bar.hits + bar.misses
    return {
      key: bar.t || `bar-${index}`,
      hit: bar.hits,
      miss: bar.misses,
      fault: bar.faults,
      total,
      rate: total ? Math.round((bar.hits / total) * 100) : null,
      fullLabel: hourly ? `${monthDay} ${hh}:00` : monthDay,
      axisLabel: hourly
        ? (index % 4 === 0 || index === last ? `${hh}时` : '')
        : (valid ? `${date.getMonth() + 1}-${String(date.getDate()).padStart(2, '0')}` : bar.label),
      hourly
    }
  })
  const peak = Math.max(1, ...rows.map((row) => row.total))
  return rows.map((row) => ({
    ...row,
    heightPct: row.total ? Math.max(3, Math.round((row.total / peak) * 100)) : 0,
    hitPct: row.total ? Math.round((row.hit / row.total) * 1000) / 10 : 0,
    missPct: row.total ? Math.round((row.miss / row.total) * 1000) / 10 : 0,
    peak
  }))
}

function nonNegative(value) {
  const num = Number(value)
  return Number.isFinite(num) && num > 0 ? Math.round(num) : 0
}
