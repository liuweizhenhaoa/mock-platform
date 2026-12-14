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
const SCALAR_TYPES = new Set(['string', 'number', 'boolean'])

let rowSequence = 0

function nextRowKey() {
  rowSequence += 1
  return `mb-${rowSequence}`
}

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

function scalarType(value) {
  if (typeof value === 'number') return 'number'
  if (typeof value === 'boolean') return 'boolean'
  return 'string'
}

/**
 * Conditions → editable rows for the three-column form. `valueType` remembers the original
 * JSON scalar type so saving an untouched existing row never turns "1000" into 1000.
 */
export function matchBodyRowsFromValue(value) {
  let conditions
  try {
    conditions = parseMatchBody(value)
  } catch (error) {
    return []
  }
  return conditions.map((condition) => {
    const operator = OPERATORS.has(condition.operator) ? condition.operator : 'equals'
    const hasValue = condition.value !== undefined && condition.value !== null
    let valueText = hasValue ? String(condition.value) : ''
    let valueType = hasValue ? scalarType(condition.value) : 'auto'
    if (operator === 'exists') {
      valueType = 'boolean'
      valueText = hasValue ? String(condition.value === true) : 'true'
    }
    return {
      key: nextRowKey(),
      path: condition.path || '',
      operator,
      valueText,
      valueType,
      // Keep "exists" without an explicit value exactly as stored; backend defaults it to true.
      omitValue: operator === 'exists' && !hasValue
    }
  })
}

function coerceScalar(text, valueType) {
  if (valueType === 'number') {
    return text.trim() !== '' && Number.isFinite(Number(text)) ? Number(text) : text
  }
  if (valueType === 'boolean') {
    if (text === 'true') return true
    if (text === 'false') return false
    return text
  }
  if (valueType === 'string') return text
  // New rows default to automatic typing: numbers and booleans stay JSON scalars.
  if (text.trim() !== '' && Number.isFinite(Number(text))) return Number(text)
  if (text === 'true') return true
  if (text === 'false') return false
  return text
}

/** One table row → the backend's { path, operator, value } object. */
export function matchBodyConditionFromRow(row = {}) {
  const operator = OPERATORS.has(row.operator) ? row.operator : 'equals'
  const path = String(row.path || '').trim()
  const text = String(row.valueText ?? '')
  if (operator === 'exists') {
    if (row.omitValue === true) return { path, operator }
    return { path, operator, value: text.trim() !== 'false' }
  }
  if (NUMERIC.has(operator)) {
    const numeric = text.trim() !== '' && Number.isFinite(Number(text))
    return { path, operator, value: numeric ? Number(text) : text }
  }
  if (operator === 'regex') {
    return { path, operator, value: text }
  }
  return { path, operator, value: coerceScalar(text, row.valueType || 'auto') }
}

export function matchBodyConditionsFromRows(rows = []) {
  return rows.map((row) => matchBodyConditionFromRow(row))
}

/** Editable rows → the JSON text stored in form.matchBodyText (empty rows become []). */
export function matchBodyTextFromRows(rows = []) {
  if (!rows.length) return ''
  return JSON.stringify(matchBodyConditionsFromRows(rows), null, 2)
}

/** Empty string when this row is valid; otherwise the same wording as the field error. */
export function matchBodyRowError(row) {
  return validateMatchBody(JSON.stringify([matchBodyConditionFromRow(row)]))
}
