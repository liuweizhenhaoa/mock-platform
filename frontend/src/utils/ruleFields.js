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
    const faultText = stepFaultError(step)
    if (faultText) return `第 ${index + 1} 步故障注入不合法：${faultText}`
  }
  return ''
}

/**
 * 故障注入（超时 / 断连）的取值范围与服务端 `FaultInjectionSupport` 保持一致：慢响应仍然只用现成的
 * `delayMs` 字段表达，避免「延迟」出现两个互相覆盖的入口；超时 / 断连才是新增的 `faultInjection`。
 */
export const FAULT_MODES = ['none', 'timeout', 'reset']
export const DEFAULT_FAULT_HOLD_MS = 15000
export const MIN_FAULT_HOLD_MS = 1000
export const MAX_FAULT_HOLD_MS = 60000

/** 四个傻瓜预设：底层是 delayMs + faultInjection 两个字段，界面上只让新手做一次选择。 */
export const RESPONSE_PRESETS = [
  { value: 'normal', label: '正常', hint: '命中后立即原样返回响应体' },
  { value: 'slow', label: '慢 N 秒', hint: '命中后先等待，再正常返回响应体' },
  { value: 'timeout', label: '超时', hint: '连接挂起一段时间后中断，调用方通常先触发自己的超时' },
  { value: 'reset', label: '断连', hint: '立即中断连接，调用方收不到完整响应' }
]

/** 当前配置对应哪个预设；故障优先，其次才是延迟。 */
export function responsePresetOf(delayMs, fault) {
  const mode = String(fault?.mode || 'none')
  if (mode === 'timeout' || mode === 'reset') return mode
  return Number(delayMs) > 0 ? 'slow' : 'normal'
}

/** 超时预设实际挂起多久（毫秒）；未填时用默认 15 秒。 */
export function faultHoldMs(fault) {
  const hold = Number(fault?.holdMs)
  return Number.isFinite(hold) && hold > 0 ? hold : DEFAULT_FAULT_HOLD_MS
}

/**
 * 选择一个预设就写一次明确的结果：`slow` 只改 `delayMs`，`timeout` / `reset` 只改 `faultInjection`
 * 并把延迟清回 0，这样「先延迟再断连」不会在界面上悄悄叠加。返回要写回的字段，调用方负责赋值。
 */
export function responsePresetPatch(preset, { seconds = 3, holdMs = DEFAULT_FAULT_HOLD_MS, delayMs = 0 } = {}) {
  if (preset === 'slow') {
    const safeSeconds = Number.isFinite(Number(seconds)) ? Math.max(0, Math.min(60, Number(seconds))) : 0
    return { delayMs: Math.round(safeSeconds * 1000), faultInjection: null }
  }
  if (preset === 'timeout') {
    const hold = Number.isFinite(Number(holdMs)) ? Number(holdMs) : DEFAULT_FAULT_HOLD_MS
    return { delayMs: 0, faultInjection: { mode: 'timeout', holdMs: Math.round(hold) } }
  }
  if (preset === 'reset') {
    return { delayMs: 0, faultInjection: { mode: 'reset', holdMs: null } }
  }
  if (preset === 'normal') {
    return { delayMs: 0, faultInjection: null }
  }
  // 未知取值：保持原样，只把故障字段清掉，避免把非法模式写进请求。
  return { delayMs, faultInjection: null }
}

export function faultInjectionError(fault) {
  if (!fault || !fault.mode || fault.mode === 'none') return ''
  if (!FAULT_MODES.includes(fault.mode)) return '故障注入只支持 正常 / 超时 / 断连'
  if (fault.mode === 'timeout') {
    const hold = fault.holdMs == null ? DEFAULT_FAULT_HOLD_MS : Number(fault.holdMs)
    if (!Number.isFinite(hold) || hold < MIN_FAULT_HOLD_MS || hold > MAX_FAULT_HOLD_MS) {
      return `超时挂起时长需在 ${MIN_FAULT_HOLD_MS}-${MAX_FAULT_HOLD_MS} 毫秒之间`
    }
  }
  return ''
}

/** 一句话说明「调用方会碰到什么」，规则列表、编辑器和批量向导共用同一份措辞。 */
export function describeFault(fault) {
  if (!fault || !fault.mode || fault.mode === 'none') return ''
  if (fault.mode === 'timeout') return `超时（挂起 ${faultHoldMs(fault)} ms 后中断连接）`
  if (fault.mode === 'reset') return '断连（立即中断连接，无完整响应）'
  return ''
}

/**
 * 响应序列「单步故障」的取值语义，与服务端 `ResponseSequenceSupport.normalizeForStep` 一一对应：
 * inherit（未设置，null）= 跟随规则级故障；none = 本步明确正常返回，即使整条规则配了故障；
 * timeout / reset = 只覆盖本步。UI 用四选一，存储里只有 null 与显式对象两种形态。
 */
export const STEP_FAULT_CHOICES = ['inherit', 'none', 'timeout', 'reset']

/** 读取某一步当前的故障选择；空值 / 陌生值都按「跟随整条规则」展示。 */
export function stepFaultChoice(step) {
  const raw = step?.faultInjection?.mode
  if (raw == null || String(raw).trim() === '') return 'inherit'
  const mode = String(raw).trim().toLowerCase()
  return STEP_FAULT_CHOICES.includes(mode) ? mode : 'inherit'
}

/** 把一次选择翻译成要写回该步的 faultInjection 值（inherit 即 null，清掉字段）。 */
export function stepFaultPatch(choice, { holdMs = DEFAULT_FAULT_HOLD_MS } = {}) {
  if (choice === 'none') return { mode: 'none', holdMs: null }
  if (choice === 'timeout') {
    const hold = Number.isFinite(Number(holdMs)) ? Number(holdMs) : DEFAULT_FAULT_HOLD_MS
    return { mode: 'timeout', holdMs: Math.round(Math.max(MIN_FAULT_HOLD_MS, Math.min(MAX_FAULT_HOLD_MS, hold))) }
  }
  if (choice === 'reset') return { mode: 'reset', holdMs: null }
  return null
}

/** 单步故障自身的校验；「跟随」与合法模式直接放行，超时档仍要卡挂起时长范围。 */
export function stepFaultError(step) {
  const raw = step?.faultInjection?.mode
  if (raw == null || String(raw).trim() === '') return ''
  const mode = String(raw).trim().toLowerCase()
  if (!FAULT_MODES.includes(mode)) return '只支持 跟随整条规则 / 正常 / 超时 / 断连'
  if (mode !== 'timeout') return ''
  const hold = step.faultInjection.holdMs == null ? DEFAULT_FAULT_HOLD_MS : Number(step.faultInjection.holdMs)
  if (!Number.isFinite(hold) || hold < MIN_FAULT_HOLD_MS || hold > MAX_FAULT_HOLD_MS) {
    return `超时挂起时长需在 ${MIN_FAULT_HOLD_MS}-${MAX_FAULT_HOLD_MS} 毫秒之间`
  }
  return ''
}
