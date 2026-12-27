/**
 * 调用日志里的「故障注入」识别与展示 helpers。
 *
 * 后端把超时 / 断连的调用记成 `000 mock 故障注入「超时中断/连接断开」…` 的响应摘要：000 是给
 * 排查用的真实口径（调用方确实没拿到可用状态码），但直接摆在列表里对新手只是一串怪数字。这里把
 * 摘要反解成中文徽标（超时 / 断连 + 挂起时长），日志列表、详情面板和规则页最近调用共用同一份解析，
 * 避免三处正则各自漂移。
 */

import { DEFAULT_FAULT_HOLD_MS } from './ruleFields.js'

const FAULT_SUMMARY_RE = /^000 mock 故障注入「(超时中断|连接断开)」：响应头已发出，响应体（(\d+) 字节）未返回，连接由服务端关闭(?:，先挂起 (\d+) ms)?/

const KIND_TO_MODE = { 超时中断: 'timeout', 连接断开: 'reset' }

/**
 * 从响应摘要反解故障注入记录；非故障（正常 200/404、历史数据、空摘要）一律返回 null，
 * 保证普通记录的状态码展示完全不变。
 */
export function faultFromSummary(responseSummary) {
  const match = String(responseSummary || '').trim().match(FAULT_SUMMARY_RE)
  if (!match) return null
  const mode = KIND_TO_MODE[match[1]]
  return {
    mode,
    kind: match[1],
    label: mode === 'timeout' ? '超时' : '断连',
    promisedBytes: Number(match[2]),
    holdMs: match[3] == null ? 0 : Number(match[3])
  }
}

export function faultFromLog(log) {
  if (!log) return null
  // 只有 HTTP 记录会带故障摘要；对 METHOD / MQ 记录同样安全（正则不会命中）。
  if (log.type && log.type !== 'HTTP') return null
  return faultFromSummary(log.responseSummary)
}

/** 徽标 tooltip：一句话说清「000」背后发生了什么。 */
export function faultBadgeTitle(fault) {
  if (!fault) return ''
  const hold = fault.mode === 'timeout'
    ? `先挂起 ${fault.holdMs || DEFAULT_FAULT_HOLD_MS} ms，`
    : ''
  return `服务端故障注入（${fault.kind}）：${hold}响应头已发出，响应体（${fault.promisedBytes} 字节）未返回，连接被服务端关闭。日志记为 000 表示调用方没有拿到可用状态。`
}

/**
 * 保存故障规则前的人话确认文案。只在故障真实生效（timeout / reset）时使用；
 * 「收不到响应体」是调用方视角的结果描述，不是字段复述。
 */
export function faultSaveConfirmText(fault, ruleName = '') {
  if (!isFaultActive(fault)) return ''
  const impact = fault.mode === 'timeout'
    ? `命中${ruleName ? `「${ruleName}」` : '本规则'}的请求将收不到响应体：服务端会先挂起 ${fault.holdMs || DEFAULT_FAULT_HOLD_MS} ms，再中断连接，调用方通常先触发自己的超时。`
    : `命中${ruleName ? `「${ruleName}」` : '本规则'}的请求将收不到响应体：服务端会在返回响应前立即断开连接，调用方看到的是连接错误。`
  return `${impact}其他规则、未命中的请求不受影响。确认按故障效果保存？`
}

/**
 * 规则列表开关「启用」故障规则时的轻确认：与编辑器保存同一套影响描述，
 * 只把落点从「保存」换成「启用即刻生效」。
 */
export function faultEnableConfirmText(fault, ruleName = '') {
  const saveText = faultSaveConfirmText(fault, ruleName)
  return saveText ? saveText.replace('确认按故障效果保存？', '启用后即刻生效，确认启用？') : ''
}

/** 批量启用里混入故障规则时的汇总文案（rules 只需 name / id / faultInjection）。 */
export function faultBatchEnableConfirmText(rules) {
  if (!rules || !rules.length) return ''
  const names = rules.map((rule) => `「${rule.name || `#${rule.id}`}」`).join('、')
  return `本批 ${rules.length} 条规则带故障注入（${names}）：启用后命中的请求将收不到响应体（超时/断连是预期效果），其他规则与未命中请求不受影响。确认启用？`
}

export function isFaultActive(fault) {
  return Boolean(fault && (fault.mode === 'timeout' || fault.mode === 'reset'))
}

/**
 * 空态「一键造样例」用的规则载荷：固定路径、永久有效、启用中，名字直接说明它是可删的样例。
 * 只新建这一条，绝不改动项目里已有的规则（含两条 DEMO 种子规则）。
 */
export const FAULT_SAMPLE_PATH = '/api/fault-sample'

export function buildFaultSampleRequest({ environmentId = null, mode = 'reset' } = {}) {
  const faultMode = mode === 'timeout' ? 'timeout' : 'reset'
  return {
    name: `故障样例·${faultMode === 'timeout' ? '超时' : '断连'}（可随时删除）`,
    path: FAULT_SAMPLE_PATH,
    method: 'ANY',
    bodyMatchType: 'NONE',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{"mock":"故障样例"}',
    delayMs: 0,
    priority: 50,
    enabled: true,
    permanent: true,
    ...(environmentId ? { environmentId } : {}),
    faultInjection: faultMode === 'timeout'
      ? { mode: 'timeout', holdMs: DEFAULT_FAULT_HOLD_MS }
      : { mode: 'reset' }
  }
}

/** 样例建好后的入口说明（人话版），复制 curl 与删除都围绕它展开。 */
export function faultSampleHint(fault, url) {
  const effect = fault?.mode === 'timeout'
    ? `先挂起 ${fault.holdMs || DEFAULT_FAULT_HOLD_MS} ms 再中断`
    : '立即断开'
  return `已造好样例：命中 ${url || FAULT_SAMPLE_PATH} 的请求会${effect}，收不到响应体。这条规则叫「故障样例」，随时可一键删除。`
}

/**
 * 从调用记录拼一条可直接粘贴执行的 curl（与日志页「复制 curl」同一实现）。
 * headersText 用后端存的换行格式；单引号按 shell 习惯转义。
 */
export function buildCurlCommand({ method = 'GET', url = '', headersText = '', body = '' }) {
  if (!url) return ''
  const upper = String(method || 'GET').toUpperCase()
  const shellQuote = (value) => `'${String(value).replace(/'/g, "'\\''")}'`
  const lines = [`curl -X ${upper} ${shellQuote(url)}`]
  const headers = String(headersText || '').split('\n').map((line) => line.trim()).filter(Boolean)
  for (const header of headers) {
    lines.push(`  -H ${shellQuote(header)}`)
  }
  if (body && upper !== 'GET' && upper !== 'HEAD') {
    lines.push(`  --data-raw ${shellQuote(body)}`)
  }
  return lines.join(' \\\n')
}
