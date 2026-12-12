/**
 * Minimal client-side contract for the HTTP rule `matchBody` field.
 *
 * The editor stores the condition list as JSON text. The backend re-validates everything, but
 * catching mistakes here keeps save-time errors next to the field instead of surfacing a raw 400.
 * Operators and semantics mirror BodyConditionMatcher on the backend.
 */

export const MATCH_BODY_OPERATORS = [
  { value: 'equals', label: 'equals 等于' },
  { value: 'notEquals', label: 'notEquals 不等于' },
  { value: 'gt', label: 'gt 大于' },
  { value: 'gte', label: 'gte 大于等于' },
  { value: 'lt', label: 'lt 小于' },
  { value: 'lte', label: 'lte 小于等于' },
  { value: 'regex', label: 'regex 正则整串匹配' },
  { value: 'exists', label: 'exists 字段存在/不存在' }
]

const OPERATORS = new Set(MATCH_BODY_OPERATORS.map((item) => item.value))
const NUMERIC = new Set(['gt', 'gte', 'lt', 'lte'])

/**
 * Accepts a JSON array, a JSON string containing one, or an empty value.
 * Returns [] for "not configured" and throws for malformed input.
 */
export function parseMatchBody(value) {
  if (value === undefined || value === null) return []
  if (Array.isArray(value)) return value
  if (typeof value !== 'string') {
    throw new Error('matchBody 必须是 JSON 数组')
  }
  const text = value.trim()
  if (!text) return []
  let parsed
  try {
    parsed = JSON.parse(text)
  } catch (error) {
    throw new Error(`matchBody JSON 非法：${error.message}`)
  }
  if (!Array.isArray(parsed)) {
    throw new Error('matchBody 必须是 JSON 数组，例如 [{"path":"amount","operator":"gte","value":1000}]')
  }
  return parsed
}

/** Empty string when valid; otherwise a message suitable for the form field. */
export function validateMatchBody(value) {
  let conditions
  try {
    conditions = parseMatchBody(value)
  } catch (error) {
    return error.message
  }
  if (conditions.length > 50) return 'matchBody 最多支持 50 个条件'
  for (let index = 0; index < conditions.length; index++) {
    const condition = conditions[index]
    const label = `第 ${index + 1} 个条件`
    if (!condition || typeof condition !== 'object' || Array.isArray(condition)) {
      return `${label}必须是对象`
    }
    if (typeof condition.path !== 'string' || !condition.path.trim()) {
      return `${label}缺少 path（如 amount 或 order.amount）`
    }
    if (/\s/.test(condition.path.trim())) {
      return `${label}的 path 不能包含空白字符`
    }
    if (!OPERATORS.has(condition.operator)) {
      return `${label}的 operator 必须是 ${[...OPERATORS].join(' / ')}`
    }
    const value = condition.value
    if (condition.operator === 'exists') {
      if (value !== undefined && value !== null && typeof value !== 'boolean') {
        return `${label}的 exists 只能填 true / false，或省略 value`
      }
      continue
    }
    if (condition.operator === 'regex') {
      if (typeof value !== 'string' || !value.trim()) {
        return `${label}的 regex 需要一个非空正则字符串`
      }
      try {
        new RegExp(value)
      } catch (error) {
        return `${label}的正则非法：${error.message}`
      }
      continue
    }
    if (NUMERIC.has(condition.operator)) {
      const numeric = typeof value === 'number'
        || (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value)))
      if (!numeric) return `${label}的 ${condition.operator} 需要数字`
      continue
    }
    if (value === undefined || value === null) {
      return `${label}的 ${condition.operator} 需要 value`
    }
    if (typeof value === 'object') {
      return `${label}的 value 只能是字符串、数字或布尔值`
    }
  }
  return ''
}

/** Payload form: a JSON array or null when empty. Throws on invalid JSON. */
export function matchBodyPayload(value) {
  const conditions = parseMatchBody(value)
  return conditions.length ? conditions : null
}

/** Read-back form: pretty JSON text, leaving malformed stored text untouched for correction. */
export function prettyMatchBody(value) {
  if (value === undefined || value === null || value === '') return ''
  try {
    const conditions = parseMatchBody(value)
    return conditions.length ? JSON.stringify(conditions, null, 2) : ''
  } catch (error) {
    return typeof value === 'string' ? value : ''
  }
}
