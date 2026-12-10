/**
 * 展示时间统一格式化：无论浏览器/机器默认时区是什么，界面都按业务时区 Asia/Shanghai 展示。
 * 后端接口时间保持显式 UTC（带 Z）或 +08:00 偏移，这里只负责显示层转换。
 */
export const DISPLAY_TIME_ZONE = 'Asia/Shanghai'

const dateTimeFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: DISPLAY_TIME_ZONE,
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23'
})

const dateFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: DISPLAY_TIME_ZONE,
  year: 'numeric',
  month: '2-digit',
  day: '2-digit'
})

const timeFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: DISPLAY_TIME_ZONE,
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hourCycle: 'h23'
})

function partsOf(formatter, value) {
  if (value === null || value === undefined || value === '') return null
  const date = value instanceof Date ? value : new Date(value)
  if (Number.isNaN(date.getTime())) return null
  const parts = {}
  for (const part of formatter.formatToParts(date)) {
    if (part.type !== 'literal') parts[part.type] = part.value
  }
  return parts
}

/** 完整时间：2026/12/10 22:50:09（Asia/Shanghai）。 */
export function formatDateTime(value, fallback = '-') {
  const parts = partsOf(dateTimeFormat, value)
  if (!parts) return fallback
  return `${parts.year}/${parts.month}/${parts.day} ${parts.hour}:${parts.minute}:${parts.second}`
}

/** 日期：2026/12/10（Asia/Shanghai）。 */
export function formatDate(value, fallback = '-') {
  const parts = partsOf(dateFormat, value)
  if (!parts) return fallback
  return `${parts.year}/${parts.month}/${parts.day}`
}

/** 时刻：22:50:09（Asia/Shanghai）。 */
export function formatTime(value, fallback = '-') {
  const parts = partsOf(timeFormat, value)
  if (!parts) return fallback
  return `${parts.hour}:${parts.minute}:${parts.second}`
}
