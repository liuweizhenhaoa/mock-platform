/**
 * Field-level validators shared by the rule editor and the interface (Case) workbench.
 *
 * They live here because both views reject the same values for the same reason, and a second copy
 * would drift the moment one view gets a better message. The platform stays authoritative; these
 * checks only turn a server-side rejection into an error shown before the request goes out.
 */

export function ipTokenValid(token) {
  const parts = String(token || '').split('/')
  if (parts.length > 2) return false
  const address = parts[0]
  const prefix = parts[1]
  if (prefix !== undefined && !/^\d+$/.test(prefix)) return false
  if (address.includes(':')) {
    return /^[0-9a-fA-F:.]+$/.test(address) && (prefix === undefined || Number(prefix) <= 128)
  }
  const octets = address.split('.')
  return octets.length === 4
    && octets.every((part) => /^\d{1,3}$/.test(part) && Number(part) <= 255)
    && (prefix === undefined || Number(prefix) <= 32)
}

export function ipSpecError(value) {
  const text = (value || '').trim()
  if (!text) return ''
  for (const token of text.split(/[,\s;]+/).filter(Boolean)) {
    if (!ipTokenValid(token)) {
      return `来源 IP 条件不合法：${token}（支持单个 IP 或 CIDR，多个用逗号分隔）`
    }
  }
  return ''
}

/**
 * The platform's sequence limits, stated the way the editor has to state them: the step count, the
 * per-step ranges and the JSON shape are all enforced server-side too, so the wording here must not
 * promise something the server will reject. `random` mode reads each step's weight (1-1000, a
 * missing weight counts as 1), so out-of-range weights are rejected here before the server says so.
 */
export const SEQUENCE_MODES = ['last', 'loop', 'random']

export function sequenceStepsError(sequence, contentType = 'application/json') {
  if (!sequence) return ''
  const steps = Array.isArray(sequence.steps) ? sequence.steps : []
  if (!steps.length) return '响应序列至少需要 1 步'
  if (steps.length > 20) return '响应序列最多 20 步'
  const mode = String(sequence.mode || 'last')
  if (!SEQUENCE_MODES.includes(mode)) return '响应序列模式只支持 last、loop 或 random'
  for (let index = 0; index < steps.length; index += 1) {
    const step = steps[index] || {}
    if (step.statusCode != null && (step.statusCode < 100 || step.statusCode > 599)) {
      return `第 ${index + 1} 步状态码需在 100-599 之间`
    }
    if (step.delayMs != null && (step.delayMs < 0 || step.delayMs > 60000)) {
      return `第 ${index + 1} 步延迟需在 0-60000 ms 之间`
    }
    if (step.weight != null) {
      const weight = Number(step.weight)
      if (!Number.isInteger(weight) || weight < 1 || weight > 1000) {
        return `第 ${index + 1} 步权重需在 1-1000 之间`
      }
    }
    const text = (step.responseBody || '').trim()
    const stepContentType = step.contentType || contentType || ''
    if (text && stepContentType.includes('json') && !text.includes('{{')) {
      try {
        JSON.parse(text)
      } catch (error) {
        return `第 ${index + 1} 步响应体 JSON 非法：${error.message}`
      }
    }
  }
  return ''
}
