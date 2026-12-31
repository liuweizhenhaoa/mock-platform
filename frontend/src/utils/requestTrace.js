// 命中追踪（backlog R28）的纯函数：追踪号校验、未命中候选与追踪解释的展示归一。
// 与后端 HttpMockService（未命中响应体）和 RequestTraceService（/trace 端点）口径对应。

export const TRACE_CONDITION_TYPES = {
  METHOD: '方法',
  PATH: '路径',
  SOURCE_IP: '来源 IP',
  HEADER: '请求头',
  QUERY: '查询参数',
  CONDITION: '条件',
  BODY: '请求体'
}

export function traceConditionLabel(type) {
  return TRACE_CONDITION_TYPES[String(type || '').toUpperCase()] || type || '条件'
}

// 追踪号前置校验（后端：空白 400、超 128 字符 400）
export function normalizeTraceId(raw) {
  const value = typeof raw === 'string' ? raw.trim() : ''
  if (!value) return { error: '请输入追踪号（响应头 X-Mock-Trace-Id 或调用方 X-Trace-Id）' }
  if (value.length > 128) return { error: '追踪号最长 128 个字符' }
  return { traceId: value }
}

export function outcomeMeta(outcome) {
  if (String(outcome || '').toUpperCase() === 'HIT') {
    return { label: '命中规则', tone: 'ok' }
  }
  return { label: '未命中', tone: 'danger' }
}

// 单条候选归一：兼容未命中响应里紧凑的候选（failedConditions 可能被截断）与追踪端点里的完整候选
export function candidateRows(candidates) {
  return (candidates || []).map((row) => {
    const failures = (row?.failedConditions || []).map((failure) => ({
      type: failure?.type || 'CONDITION',
      typeLabel: traceConditionLabel(failure?.type),
      key: failure?.key || '',
      message: failure?.message || '',
      expected: failure?.expected ?? '',
      actual: failure?.actual ?? ''
    }))
    const failedCount = Number.isFinite(Number(row?.failedCount))
      ? Number(row.failedCount)
      : failures.length
    return {
      ruleId: row?.ruleId,
      ruleName: row?.ruleName || `规则 #${row?.ruleId ?? '?'}`,
      label: `#${row?.ruleId ?? '?'} ${row?.ruleName || ''}`.trim(),
      matched: Boolean(row?.matched),
      failedCount,
      failures,
      firstFailure: row?.firstFailure || failures[0]?.message || '',
      shadowedBy: row?.shadowedBy || null,
      shadowedByName: row?.shadowedByName || ''
    }
  })
}

// 未命中响应体里的最近候选（来自 HttpMockService.nearestCandidates）
export function missCandidatesFromBody(payload) {
  if (!payload || typeof payload !== 'object') return []
  return candidateRows(Array.isArray(payload.candidates) ? payload.candidates : [])
}

// 追踪端点 nearest（未命中时的前 3 个最接近候选）
export function nearestRows(trace) {
  const raw = trace?.explanation?.nearest || []
  return raw.map((row) => ({
    ruleId: row?.ruleId,
    ruleName: row?.ruleName || `规则 #${row?.ruleId ?? '?'}`,
    label: `#${row?.ruleId ?? '?'} ${row?.ruleName || ''}`.trim(),
    failedCount: Number(row?.failedCount) || 0,
    firstFailure: row?.firstFailure || '',
    shadowedByName: row?.shadowedByName || ''
  }))
}

// 未命中提示：优先用后端 hint，缺省时本地兜底（旧版后端 / 无 hint 的错误响应）
export function missHintText(payload) {
  if (!payload || typeof payload !== 'object') return ''
  if (typeof payload.hint === 'string' && payload.hint.trim()) return payload.hint.trim()
  if (payload.matched === false || payload.missReason) {
    return '请求未命中任何 Mock 规则；探针拦截业务出站请求时会回退真实服务，/mock 入口不会透传。'
  }
  return ''
}

export function traceHeadline(trace) {
  if (!trace) return ''
  return trace.explanation?.title
    || (trace.matched
      ? `命中规则 #${trace.ruleId}「${trace.ruleName || ''}」`
      : `未命中任何规则（${trace.missReason || 'UNKNOWN'}）`)
}

export function traceFallbackText(trace) {
  if (!trace || !trace.fallbackToReal) return ''
  return 'HTTP 未命中时，探针拦截的业务出站请求会回退真实服务；/mock 入口不透传，直接返回 404。'
}
