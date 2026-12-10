import { formatDateTime } from './time.js'

export const EXPIRY_OPTIONS = [
  // Keep the labels neutral: new rules default to "永久", so no option may claim to be
  // the default. The editor copies the actual default explicitly.
  { label: '24 小时', value: '24h' },
  { label: '1 小时', value: '1h' },
  { label: '1 天', value: '1d' },
  { label: '7 天', value: '7d' },
  { label: '永久', value: 'permanent' }
]

export const EXPIRY_OPTIONS_WITH_KEEP = [
  { label: '保持当前有效期', value: 'keep' },
  ...EXPIRY_OPTIONS
]

const HOURS = { '1h': 1, '24h': 24, '1d': 24, '7d': 24 * 7 }

/**
 * Converts the UI expiry mode into request fields. "keep" omits both fields so an update keeps
 * the current expiresAt, while "permanent" explicitly requests a null expiry.
 */
export function expiryPayload(mode) {
  if (mode === 'keep') return {}
  if (mode === 'permanent') return { expiresAt: null, permanent: true }
  const hours = HOURS[mode] ?? 24
  return {
    expiresAt: new Date(Date.now() + hours * 3600 * 1000).toISOString(),
    permanent: false
  }
}

export function formatExpiry(value) {
  if (!value) return '永久'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '永久'
  return formatDateTime(date)
}

export function remainingText(seconds) {
  if (seconds === null || seconds === undefined) return '永久'
  if (seconds <= 0) return '已到期'
  const minutes = Math.floor(seconds / 60)
  if (minutes < 60) return `${minutes} 分钟`
  const hours = Math.floor(minutes / 60)
  if (hours < 24) return `${hours} 小时 ${minutes % 60} 分钟`
  return `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`
}
