<script setup>
/**
 * The interface (Case) view of HTTP rules: cards on the left, the Cases of one interface in the
 * middle, and "what happens if I pick this / who does it affect" on the right.
 *
 * It never invents a platform concept — every card and every switch is an ordinary rule read through
 * `utils/endpointCases.js`, so the workbench, the browser SDK and the mock server all describe the
 * same thing. Writing here is deliberately narrow: the marker header, the Case name, the business
 * conditions people actually reason about, and the response. Anything the workbench cannot show
 * faithfully (structured conditions, target host, per-step headers) is left untouched and the full
 * editor is one click away.
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from '../element'
import {
  cloneHttpRule,
  createHttpRule,
  deleteHttpRule,
  getHttpRuleHitStats,
  getHttpRuleSequenceState,
  resetHttpRuleSequence,
  updateHttpRule
} from '../api/httpRules'
import {
  bodyRowsFromRule,
  CASE_MARKER_HEADER,
  caseClaimOf,
  caseDraftFromRule,
  caseImpact,
  conditionListOf,
  describeCase,
  endpointUsage,
  evidenceSummary,
  exampleRequestForCase,
  filterEndpoints,
  groupByEndpoint,
  hasFaultInjection,
  headerMapOf,
  hitStatsPhase,
  indexHitStats,
  isSwitchableCase,
  markerConditionOf,
  markerConditionText,
  nextCaseSelection,
  orphanTrafficNote,
  pickedCaseOf,
  recommendedPriority,
  ruleUsage,
  suggestCaseName,
  withCaseMarker,
  withoutCaseMarker
} from '../utils/endpointCases'
import { isTemplateRule } from '../utils/rulePrecedence'
import {
  MAX_FAULT_HOLD_MS,
  MIN_FAULT_HOLD_MS,
  RESPONSE_PRESETS,
  describeFault,
  faultHoldMs,
  faultInjectionError,
  ipSpecError,
  responsePresetOf,
  responsePresetPatch,
  sequenceStepsError
} from '../utils/ruleFields'
import { confirmAction } from '../utils/confirm'
import { exampleMockUrl } from '../utils/endpoint'
import { faultFromSummary } from '../utils/faultLog'
import { EXPIRY_OPTIONS, EXPIRY_OPTIONS_WITH_KEEP, expiryPayload } from '../utils/expiry'
import { formatDateTime } from '../utils/time'
import { formatJsonText } from '../utils/jsonFormat'
import EmptyState from './ui/EmptyState.vue'
import PtBadge from './ui/PtBadge.vue'
import PtIcon from './ui/PtIcon.vue'

const props = defineProps({
  rules: { type: Array, default: () => [] },
  projectId: { type: [Number, String], default: null },
  projectCode: { type: String, default: '' },
  environment: { type: Object, default: null },
  isProduction: { type: Boolean, default: false },
  loading: { type: Boolean, default: false }
})
const emit = defineEmits(['changed', 'open-rule', 'edit-rule', 'open-impact', 'refresh', 'open-logs', 'open-trend'])

const keyword = ref('')
const onlyIssues = ref(false)
const openKey = ref('')
const activeCaseId = ref(null)
const pickedKeys = ref([])
const pickedCaseIds = ref([])
const busyId = ref('')
const sequenceState = ref(null)
const sequenceLoading = ref(false)
const hitStats = ref(null)
const statsLoading = ref(false)
const statsError = ref('')

const environmentId = computed(() => props.environment?.id ?? null)
const environmentCode = computed(() => props.environment?.code || '')

/**
 * The rules the workbench may compare a Case against. Same scope the cards use, so the impact panel
 * never counts a rule the interface list hides.
 */
const scopedRules = computed(() => props.rules.filter((rule) => {
  if (!rule || !rule.path) return false
  if (isTemplateRule(rule)) return false
  return environmentId.value == null
    || rule.environmentId == null
    || rule.environmentId === environmentId.value
}))
const endpoints = computed(() => groupByEndpoint(scopedRules.value, { environmentId: environmentId.value }))
const visibleEndpoints = computed(() => {
  const list = filterEndpoints(endpoints.value, keyword.value)
  if (!onlyIssues.value) return list
  return list.filter((entry) => entry.issues.some((issue) => issue.level === 'warning'))
})
const concreteEndpoints = computed(() => visibleEndpoints.value.filter((entry) => !entry.wildcard))
const wildcardEndpoints = computed(() => visibleEndpoints.value.filter((entry) => entry.wildcard))
const activeEndpoint = computed(() => visibleEndpoints.value.find((entry) => entry.key === openKey.value)
  || visibleEndpoints.value[0]
  || null)
// The detail/impact panel is closed until a Case row is clicked, so the middle column keeps its width.
const activeCase = computed(() => pickedCaseOf(activeEndpoint.value?.cases, activeCaseId.value))
const activeFallback = computed(() => (activeEndpoint.value?.cases || [])
  .find((entry) => entry.kind === 'fallback' || entry.kind === 'any') || null)
/**
 * The real traffic of this environment, read once per open/switch/refresh. Every number below comes out
 * of `utils/endpointCases.js` so the cards, the Case rows and the sidebar cannot disagree, and an absent
 * read stays absent: the panel says 「没读到」 instead of showing a zero that would read as "unused".
 */
const usageIndex = computed(() => indexHitStats(hitStats.value))
const usagePhase = computed(() => hitStatsPhase({
  loading: statsLoading.value,
  error: statsError.value,
  index: usageIndex.value
}))
const usageByCard = computed(() => {
  const out = {}
  endpoints.value.forEach((entry) => {
    out[entry.key] = endpointUsage(usageIndex.value, entry)
  })
  return out
})
const caseUsage = (entry) => ruleUsage(usageIndex.value, entry?.id)
const cardUsage = (entry) => (entry ? usageByCard.value[entry.key] || null : null)
/** True once the read actually answered; 「无命中」 is only said by a number, never by a missing read. */
const usageReady = computed(() => usagePhase.value === 'ready' || usagePhase.value === 'empty')
const windowLabel = computed(() => `近 ${usageIndex.value.windowHours}h`)

/** One Case row: how often it answered and when, or the honest reason there is no figure. */
function hitText(entry) {
  const usage = caseUsage(entry)
  if (!usageReady.value) return `${windowLabel.value} 未统计`
  if (!usage) return `${windowLabel.value} 无命中`
  return `${windowLabel.value} ${usage.hits} 次 · 最近 ${relTime(usage.lastHitAt)}`
}

function hitEvidence(entry) {
  return evidenceSummary(caseUsage(entry))
}

/**
 * Whether this Case's newest request actually got the marker it sent. The platform answers that per hit
 * (`lastCaseClaimed`); saying it here instead of in the template keeps the row, the card and the sidebar
 * from describing the same request three different ways. A row's newest hit is that rule's own, so the row
 * knows whether it is the interface's default answer — the difference between 「由兜底规则回答」 and
 * naming the business rule that swallowed the marker.
 */
function hitClaim(entry) {
  return caseClaimOf(caseUsage(entry), { fallback: entry?.kind === 'fallback' })
}

/** Where the hits the headline leaves out went, so the bar and the cards never quietly disagree. */
const orphanNote = computed(() => (usageReady.value ? orphanTrafficNote(usageIndex.value.totals) : ''))

/** The selected Case's newest request, read the same way its row reads it. */
const activeCaseClaim = computed(() => caseClaimOf(impact.value.usage,
  { fallback: activeCase.value?.kind === 'fallback' }))

/** The card-level traffic pill, or nothing at all when there is no traffic to report. */
function hitPill(entry) {
  const usage = cardUsage(entry)
  if (!usageReady.value || !usage) return null
  if (usage.hits) return { tone: 'ok', text: `${windowLabel.value} ${usage.hits} 次命中` }
  if (usage.misses) return { tone: 'warn', text: `${windowLabel.value} ${usage.misses} 次没命中` }
  return null
}

/** The interface roll-up: this card's Cases together, plus the requests that answered nothing. */
function trafficText(entry) {
  const usage = cardUsage(entry)
  if (!usageReady.value) return `${windowLabel.value} 未统计`
  const hits = usage?.hits || 0
  const misses = usage?.misses || 0
  if (!hits && !misses) return `${windowLabel.value} 无流量`
  const parts = [`${hits} 次命中`]
  if (misses) parts.push(`${misses} 次没命中`)
  // 故障注入是命中的子集，文案用「其中」，避免有人把它加到总量里。
  if (usage?.faults) parts.push(`其中 ${usage.faults} 次被故障注入`)
  return `${windowLabel.value} ${parts.join(' · ')}`
}

/** 卡片上的独立故障徽标：命中数照常说话，被拦截的部分单独提醒。 */
function cardFaultText(entry) {
  const faults = cardUsage(entry)?.faults || 0
  return faults ? `${faults} 次故障注入` : ''
}

/** Why the interface got 404s, as machine reasons; a wildcard card also says how many URLs. */
function missReasonText(entry) {
  const usage = cardUsage(entry)
  const reasons = Object.entries(usage?.reasons || {})
    .sort((a, b) => Number(b[1] || 0) - Number(a[1] || 0))
    .map(([reason, count]) => `${reason} ×${count}`)
  if (!reasons.length) return ''
  // A wildcard card folds many concrete URLs into one number, so say how many.
  const spread = entry?.wildcard && usage.missRows.length > 1
    ? `（${usage.missRows.length} 个具体 URL）`
    : ''
  return `${reasons.join('、')}${spread}`
}

/** The bar-level answer to "is this environment being used at all right now". */
const trafficTotals = computed(() => {
  if (usagePhase.value === 'loading') return `${windowLabel.value} 流量统计中…`
  if (usagePhase.value === 'error') return '流量统计未读到'
  if (usagePhase.value === 'idle') return '流量统计未读取'
  const { hits, misses, faults } = usageIndex.value.totals
  if (!Number(hits) && !Number(misses)) return `${windowLabel.value} 无流量`
  const parts = [`${hits} 次命中`]
  if (Number(misses)) parts.push(`${misses} 次没命中`)
  if (Number(faults)) parts.push(`其中 ${faults} 次被故障注入`)
  return `${windowLabel.value} ${parts.join(' · ')}`
})

/** 「在日志中查看」: the logs page reads the same filter contract, so the evidence stays one click away. */
function openCaseLogs(entry) {
  if (!entry?.id) return
  emit('open-logs', { ruleId: entry.id, caseName: caseTitle(entry) })
}
function openEndpointLogs(endpoint) {
  if (!endpoint) return
  emit('open-logs', { path: endpoint.path, method: endpoint.method, matched: false })
}
/** 趋势入口：卡片带整个接口的规则集 + 已折叠的未命中 URL；Case 行只带自己一条规则。 */
function openCaseTrend(entry) {
  if (!entry?.id) return
  emit('open-trend', { title: caseTitle(entry), ruleIds: [entry.id], paths: [] })
}
function openEndpointTrend(endpoint) {
  if (!endpoint) return
  emit('open-trend', {
    title: `${endpoint.method} ${endpoint.path}`,
    ruleIds: (endpoint.rules || []).map((rule) => rule?.id).filter((id) => id != null),
    paths: [...new Set((cardUsage(endpoint)?.missRows || []).map((row) => row.path).filter(Boolean))]
  })
}
/** 最近一次命中实际是不是故障回答（超时/断连），用与日志徽标同一把解析器。 */
const lastHitFault = computed(() => faultFromSummary(impact.value.usage?.lastSummary))
async function loadHitStats() {
  if (!props.projectId || !environmentCode.value) {
    hitStats.value = null
    statsError.value = ''
    return
  }
  statsLoading.value = true
  try {
    const { data } = await getHttpRuleHitStats(props.projectId, environmentCode.value)
    hitStats.value = data
    statsError.value = ''
  } catch (error) {
    hitStats.value = null
    statsError.value = error.response?.data?.message || error.message || '命中统计读取失败'
  } finally {
    statsLoading.value = false
  }
}
const impact = computed(() => {
  if (!activeCase.value) return { shades: [], order: [], nextIfDisabled: null, usage: null }
  return caseImpact(activeCase.value, scopedRules.value, {
    environmentId: environmentId.value,
    usage: usageIndex.value.byRule
  })
})
const activeCases = computed(() => activeEndpoint.value?.cases || [])
const pickedCases = computed(() => activeCases.value.filter((entry) => pickedCaseIds.value.includes(entry.id)))
const caseAllPicked = computed(() => activeCases.value.length > 0
  && pickedCases.value.length === activeCases.value.length)
const casePartPicked = computed(() => pickedCases.value.length > 0
  && pickedCases.value.length < activeCases.value.length)
const stats = computed(() => endpoints.value.reduce((acc, entry) => {
  acc.interfaces += 1
  acc.cases += entry.cases.length
  acc.switchable += entry.switchableCount
  if (entry.issues.some((issue) => issue.level === 'warning')) acc.issues += 1
  return acc
}, { interfaces: 0, cases: 0, switchable: 0, issues: 0 }))
const pickedRules = computed(() => endpoints.value
  .filter((entry) => pickedKeys.value.includes(entry.key))
  .flatMap((entry) => entry.rules))

const KIND_LABEL = {
  switch: '可手动切',
  business: '按业务字段',
  fallback: '默认兜底',
  any: '任意 Case'
}
const KIND_TONE = { switch: 'accent', business: 'purple', fallback: 'ok', any: 'warn' }
const CONDITION_LABEL = { query: 'query', body: 'body', header: 'header', ip: '来源 IP' }
const MODES = [
  {
    value: 'fallback',
    label: '默认兜底',
    hint: '不带业务条件。没选 Case 的请求都落在这里'
  },
  {
    value: 'business',
    label: '按业务字段',
    hint: '用 Query / Body / Header 里的真实字段命中，最常用'
  },
  {
    value: 'ip',
    label: '按来源 IP',
    hint: '只有指定 IP / CIDR 的调用方命中，适合单人联调'
  }
]
const SEQUENCE_LIMITS = [
  '最多 20 步，模式支持「固定最后一步」「循环」和「加权随机」',
  '加权随机按步骤权重（1-1000，默认 1）抽取一步，权重越大越常返回',
  '步骤计数只在内存里：平台重启后从第 1 步重新开始',
  '多实例部署时游标不共享，同一个 Case 在不同机器上可能不同步',
  '游标按规则共享，不区分环境和调用方（每人独立游标本期没有）',
  '规则默认 24 小时过期；顺序/随机场景通常要留久一点，可在有效期里选',
  '生产环境禁止启用带响应序列的规则'
]
const STEP_BODY = '{\n  "step": 1\n}'

function pickEndpoint(entry) {
  openKey.value = entry.key
  // Switching interfaces closes the detail panel instead of carrying the previous Case over.
  activeCaseId.value = null
}

function toggleCasePick(entry) {
  const id = entry?.id
  if (id == null) return
  pickedCaseIds.value = pickedCaseIds.value.includes(id)
    ? pickedCaseIds.value.filter((value) => value !== id)
    : [...pickedCaseIds.value, id]
}

function toggleAllCases() {
  pickedCaseIds.value = caseAllPicked.value ? [] : activeCases.value.map((entry) => entry.id)
}

function clearCasePick() {
  pickedCaseIds.value = []
}

function selectCase(entry) {
  activeCaseId.value = nextCaseSelection(activeCaseId.value, entry.id)
}

function closeCasePanel() {
  activeCaseId.value = null
}

/** Esc closes the detail panel; a dialog on top keeps its own Esc handling. */
function onWorkbenchKeydown(event) {
  if (event.key !== 'Escape' || dialogVisible.value) return
  if (activeCaseId.value != null) closeCasePanel()
}

onMounted(() => window.addEventListener('keydown', onWorkbenchKeydown))
onBeforeUnmount(() => window.removeEventListener('keydown', onWorkbenchKeydown))

function toggleEndpoint(entry) {
  pickedKeys.value = pickedKeys.value.includes(entry.key)
    ? pickedKeys.value.filter((key) => key !== entry.key)
    : [...pickedKeys.value, entry.key]
}

function hasAdvancedConditions(rule) {
  return Boolean(conditionListOf(rule?.matchConditions).length
    || String(rule?.bodyMatchType || 'NONE').toUpperCase() !== 'NONE'
    || rule?.targetHost)
}

function relTime(value) {
  const stamp = Date.parse(value || '')
  if (!stamp) return '未记录'
  const minutes = Math.max(0, Math.round((Date.now() - stamp) / 60000))
  if (minutes < 60) return `${minutes} 分钟前`
  if (minutes < 60 * 24) return `${Math.round(minutes / 60)} 小时前`
  return formatDateTime(value)
}

function caseTitle(entry) {
  return entry.name || entry.rule?.name || `规则 #${entry.id}`
}

/** The command a colleague pastes into the console — the same handle the debug panel calls. */
function switchCommand(endpoint, entry) {
  return `window.__mock.case(${JSON.stringify(endpoint.key)}, ${JSON.stringify(entry.name)})`
}

function caseCurl(endpoint, entry) {
  const base = exampleMockUrl(props.projectCode, endpoint?.path || entry?.rule?.path || '')
    || `http://<平台地址>/mock/${props.projectCode}${endpoint?.path || entry?.rule?.path || ''}`
  return exampleRequestForCase(entry?.rule || {}, {
    baseUrl: base,
    envCode: environmentCode.value || '<env>',
    method: endpoint?.method,
    marker: entry?.switchable && entry?.name ? entry.name : ''
  }).curl
}

/**
 * 命中自检（backlog #3）：把 Case 的业务字段（Query / Body / Header 条件）翻成示例请求，
 * 「在线试一下」直接打真实 /mock，用响应头 X-Mock-Rule-Id 判定到底命中了谁。
 */
const trial = reactive({ running: false, error: '', result: null })

const caseExample = computed(() => {
  const entry = activeCase.value
  if (!entry) return null
  const rule = entry.rule || {}
  const base = exampleMockUrl(props.projectCode, activeEndpoint.value?.path || rule.path || '')
  const example = exampleRequestForCase(rule, {
    baseUrl: base,
    envCode: environmentCode.value,
    method: activeEndpoint.value?.method,
    marker: entry.switchable && entry.name ? entry.name : ''
  })
  if (hasFaultInjection(rule)) {
    example.runnable = false
    example.notes = [
      '这条 Case 配了故障注入，在线试会被挂起/断连拦住，请用 curl 在终端验证。',
      ...example.notes
    ]
  }
  return example
})

watch(() => activeCase.value?.id, () => {
  trial.error = ''
  trial.result = null
})

async function trialCaseHit() {
  const example = caseExample.value
  if (!example?.runnable || trial.running) return
  trial.running = true
  trial.error = ''
  trial.result = null
  try {
    const response = await fetch(example.url, {
      method: example.method,
      headers: example.fetchHeaders,
      body: example.fetchBody ?? undefined
    })
    const ruleId = response.headers.get('X-Mock-Rule-Id')
    const hit = response.headers.get('X-Mock-Result')
    const entry = activeCase.value
    if (hit === 'HIT' && String(ruleId) === String(entry?.id)) {
      trial.result = { ok: true, text: `命中了这条 Case（${response.status}）` }
    } else if (hit === 'HIT') {
      const other = (activeEndpoint.value?.cases || []).find((c) => String(c.id) === String(ruleId))
      trial.result = {
        ok: false,
        text: `被「${other ? caseTitle(other) : `规则 #${ruleId}`}」接走，没命中这条 Case：对照示例检查条件与优先级分层`
      }
    } else {
      trial.result = {
        ok: false,
        text: `未命中（${response.status} ${response.headers.get('X-Mock-Reason') || hit || 'NO_RULE'}）：示例没表达的读法（正则/取反/IP）需手工构造请求`
      }
    }
  } catch (error) {
    trial.error = `浏览器请求失败：${error?.message || error}。可在终端用 curl 复核。`
  } finally {
    trial.running = false
  }
}

async function copyText(text, label = '内容') {
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(`${label}已复制`)
  } catch (error) {
    ElMessage.error('浏览器拒绝了剪贴板写入，请手动选中复制')
  }
}

// ---------------------------------------------------------------- Case 编辑弹窗（S2）

const dialogVisible = ref(false)
const dialogSaving = ref(false)
const dialogError = ref('')
const advancedPanels = ref([])
const draft = reactive(blankDraft())

function blankDraft() {
  return {
    id: null,
    original: null,
    method: 'GET',
    path: '',
    name: '',
    caseName: '',
    switchable: true,
    mode: 'fallback',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{\n  "ok": true\n}',
    delayMs: 0,
    faultInjection: null,
    priority: 10,
    enabled: true,
    queryRows: [],
    headerRows: [],
    bodyRows: [],
    sourceIps: '',
    sequenceOn: false,
    sequence: null,
    expiry: '24h',
    environmentId: null
  }
}

function resetDraft() {
  Object.assign(draft, blankDraft())
  dialogError.value = ''
  advancedPanels.value = []
}

const FAULT_SHORT_LABEL = { timeout: '超时', reset: '断连' }

function faultBadgeText(fault) {
  return FAULT_SHORT_LABEL[String(fault?.mode || '')] || ''
}

/**
 * Case 弹窗里的「响应方式」：与规则编辑器同一套预设，只是尺寸更紧凑。底层仍是 `delayMs` +
 * `faultInjection` 两个字段，所以从「按规则」视图、SDK 或导入进来的规则不会丢配置。
 */
const draftResponsePreset = computed(() => responsePresetOf(draft.delayMs, draft.faultInjection))
const draftSlowSeconds = computed({
  get: () => Math.round((Number(draft.delayMs) || 0) / 10) / 100,
  set: (value) => {
    const seconds = Number.isFinite(Number(value)) ? Number(value) : 0
    draft.delayMs = Math.round(Math.max(0, Math.min(60, seconds)) * 1000)
  }
})
const draftTimeoutHoldMs = computed({
  get: () => faultHoldMs(draft.faultInjection),
  set: (value) => {
    const hold = Number.isFinite(Number(value)) ? Number(value) : 0
    draft.faultInjection = {
      mode: 'timeout',
      holdMs: Math.max(MIN_FAULT_HOLD_MS, Math.min(MAX_FAULT_HOLD_MS, Math.round(hold)))
    }
  }
})

const draftFaultHint = computed(() => {
  if (draftResponsePreset.value === 'slow') return '命中后先等待，再照常返回上面的响应体，用来验证 loading 与重试。'
  if (draftResponsePreset.value === 'timeout') return '连接挂住不出结果再中断，调用方通常会先触发自己的超时；响应头带 X-Mock-Fault: timeout。'
  if (draftResponsePreset.value === 'reset') return '立即中断连接，响应体不会发出：fetch 直接 reject、curl 报 transfer closed；证据头 X-Mock-Fault: reset。'
  return '命中后立即原样返回响应体，不做任何破坏。'
})

function applyDraftResponsePreset(preset) {
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止配置故障注入')
    return
  }
  const patch = responsePresetPatch(preset, {
    seconds: draftSlowSeconds.value || 3,
    holdMs: draftTimeoutHoldMs.value
  })
  draft.delayMs = patch.delayMs
  draft.faultInjection = patch.faultInjection
}

function openCreateCase(endpoint = null) {
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止创建 Mock 规则')
    return
  }
  resetDraft()
  if (endpoint) {
    draft.method = endpoint.method
    draft.path = endpoint.path
    const fallback = endpoint.cases.find((entry) => entry.kind === 'fallback' || entry.kind === 'any')
    // A new Case starts out hand-switchable, so it has to outrank the fallback or the switch
    // looks broken: the platform would still answer with the fallback.
    draft.priority = recommendedPriority(draft.switchable ? 'new-case' : '', fallback?.priority ?? 0)
  }
  draft.environmentId = environmentId.value
  dialogVisible.value = true
}

function openEditCase(entry, { edit = true } = {}) {
  const rule = entry.rule
  if (edit && props.isProduction) {
    ElMessage.warning('生产环境禁止修改 Mock 规则')
    return
  }
  resetDraft()
  const original = JSON.parse(JSON.stringify(rule || {}))
  const marker = markerConditionOf(original)
  // Both fields arrive as JSON text from the API, so they are read through the same helpers the
  // grouping uses; spreading a string would produce numbered rows.
  const queryRows = Object.entries(headerMapOf(original.matchQuery)).map(([name, value]) => ({ name, value: String(value ?? '') }))
  const headerRows = Object.entries(headerMapOf(original.matchHeaders))
    .filter(([name]) => name.toLowerCase() !== CASE_MARKER_HEADER.toLowerCase())
    .map(([name, value]) => ({ name, value: value === '*' ? '' : String(value ?? ''), exists: value === '*' }))
  const ipCondition = (entry.conditions || []).find((cond) => cond.kind === 'ip')
  // Body 字段行只收结构化 dot-path 条件；legacy 整串匹配（bodyMatchType）不在弹窗里编辑，原样保留。
  const bodyRows = bodyRowsFromRule(original)
  Object.assign(draft, {
    id: original.id ?? null,
    original,
    method: String(original.method || 'GET').toUpperCase(),
    path: original.path || '',
    name: original.name || '',
    caseName: marker && !marker.wildcard ? String(marker.value) : '',
    switchable: isSwitchableCase(original),
    mode: ipCondition ? 'ip' : (queryRows.length || headerRows.length || bodyRows.length ? 'business' : 'fallback'),
    statusCode: Number(original.statusCode || 200),
    contentType: original.contentType || 'application/json',
    responseBody: original.responseBody || '',
    delayMs: Number(original.delayMs || 0),
    faultInjection: original.faultInjection || null,
    priority: Number(original.priority || 0),
    enabled: original.enabled !== false,
    queryRows,
    headerRows,
    bodyRows,
    sourceIps: original.sourceIps || ipCondition?.value || '',
    sequenceOn: Boolean(original.responseSequence?.steps?.length),
    sequence: original.responseSequence ? JSON.parse(JSON.stringify(original.responseSequence)) : null,
    expiry: 'keep',
    environmentId: original.environmentId ?? environmentId.value
  })
  if (headerRows.length) advancedPanels.value = ['headers']
  dialogVisible.value = true
}

/** 「再做一个一样的 Case」：条件复制过来，名字必须换，否则会撞名。 */
function cloneCase(entry) {
  openEditCase(entry)
  const base = caseDraftFromRule(entry.rule)
  draft.id = null
  draft.original = null
  draft.name = base.name
  draft.expiry = '24h'
  if (draft.switchable) {
    draft.caseName = suggestCaseName(`${draft.caseName || entry.name || 'case'}-2`)
  }
}

function currentStepAsSequence() {
  return {
    statusCode: Number(draft.statusCode) || 200,
    contentType: draft.contentType || 'application/json',
    responseBody: draft.responseBody || STEP_BODY,
    delayMs: Number(draft.delayMs) || 0,
    weight: 1
  }
}

function toggleSequence(on) {
  draft.sequenceOn = on
  if (on && !draft.sequence?.steps?.length) {
    draft.sequence = { mode: 'last', steps: [currentStepAsSequence()] }
  }
}

function addSequenceStep() {
  if (!draft.sequence) {
    draft.sequence = { mode: 'last', steps: [currentStepAsSequence()] }
  }
  const last = draft.sequence.steps.at(-1) || currentStepAsSequence()
  draft.sequence.steps.push({
    statusCode: last.statusCode ?? 200,
    contentType: last.contentType || draft.contentType,
    responseBody: last.responseBody || STEP_BODY,
    delayMs: last.delayMs ?? 0,
    weight: last.weight ?? 1
  })
}

function onSequenceModeChange(mode) {
  if (mode !== 'random') return
  for (const step of draft.sequence?.steps || []) {
    if (step.weight == null) step.weight = 1
  }
}

function removeSequenceStep(index) {
  const steps = draft.sequence?.steps || []
  if (steps.length <= 1) {
    toggleSequence(false)
    return
  }
  steps.splice(index, 1)
}

function pickMode(mode) {
  draft.mode = mode
}

function rowsToJson(rows) {
  const out = {}
  for (const row of rows || []) {
    const name = String(row?.name || '').trim()
    if (!name) continue
    const value = String(row?.value ?? '').trim()
    out[name] = row?.exists && !value ? '*' : value
  }
  return Object.keys(out).length ? out : null
}

/** Body 行给结构化条件的值：后端按 JSON 类型比较，纯数字/布尔要还原成对应类型。 */
function typedRowValue(value) {
  const text = String(value ?? '').trim()
  if (text === 'true') return true
  if (text === 'false') return false
  if (text !== '' && /^-?\d+(\.\d+)?$/.test(text)) return Number(text)
  return text
}

function autoCaseName() {
  const segment = String(draft.path || '/').split('/').filter(Boolean).pop() || 'case'
  return draft.caseName ? `${segment}-${draft.caseName}` : `${segment}-case`
}

/** The rule the platform would store. Fields the workbench does not show are preserved verbatim. */
function buildDraftPayload() {
  const payload = { ...(draft.original || {}) }
  // The API hands the structured conditions back as JSON text, but the request wants a list, so the
  // untouched-through field is converted rather than echoed as a string. null stays null.
  if (payload.matchConditions != null) payload.matchConditions = conditionListOf(payload.matchConditions)
  const steps = draft.sequenceOn ? (draft.sequence?.steps || []) : []
  // Body 字段行写入结构化条件（source=BODY）；其余来源的结构化条件原样透传，
  // 标记行由 with/withoutCaseMarker 统一维护，legacy 整串 Body 匹配不经过这里。
  const bodyConditions = draft.mode === 'business'
    ? (draft.bodyRows || [])
        .map((row) => {
          const operator = row?.operator || 'equals'
          return {
            source: 'BODY',
            field: String(row?.name || '').trim(),
            operator,
            value: operator === 'exists' ? null : typedRowValue(row?.value)
          }
        })
        .filter((row) => row.field)
    : []
  const conditions = conditionListOf(payload.matchConditions ?? null)
    .filter((condition) => !(condition
      && String(condition.source || 'HEADER').toUpperCase() === 'BODY'))
    .concat(bodyConditions)
  Object.assign(payload, {
    name: draft.name.trim() || autoCaseName(),
    path: draft.path.trim(),
    method: draft.method,
    statusCode: Number(draft.statusCode) || 200,
    contentType: draft.contentType || 'application/json',
    responseBody: steps.length ? '' : draft.responseBody,
    delayMs: Number(draft.delayMs) || 0,
    faultInjection: draft.faultInjection || null,
    priority: Number(draft.priority) || 0,
    enabled: draft.enabled !== false,
    environmentId: draft.environmentId ?? environmentId.value,
    matchQuery: draft.mode === 'business' ? rowsToJson(draft.queryRows) : null,
    matchHeaders: draft.mode === 'business' || draft.mode === 'fallback' || draft.mode === 'ip'
      ? rowsToJson(draft.headerRows)
      : null,
    sourceIps: draft.mode === 'ip' ? (draft.sourceIps.trim() || null) : null,
    matchConditions: conditions.length ? conditions : null,
    responseSequence: steps.length ? draft.sequence : null
  })
  Object.assign(payload, expiryPayload(draft.expiry))
  return draft.switchable ? withCaseMarker(payload, draft.caseName) : withoutCaseMarker(payload)
}

const draftProblems = computed(() => {
  const out = []
  const path = String(draft.path || '').trim()
  if (!path) out.push({ field: 'path', text: '请填写接口路径' })
  else if (!path.startsWith('/')) out.push({ field: 'path', text: '路径需以 / 开头，例如 /api/pay' })
  if (draft.switchable && !suggestCaseName(draft.caseName)) {
    out.push({
      field: 'caseName',
      text: `Case 名要作为 ${CASE_MARKER_HEADER} 的头值发送：需用 ASCII 字母数字开头，可含 . _ : -，最长 64 个字符`
    })
  }
  const duplicated = (activeEndpoint.value?.cases || []).filter((entry) => entry.id !== draft.id
    && entry.switchable
    && entry.name
    && entry.name.toLowerCase() === String(draft.caseName || '').trim().toLowerCase())
  if (draft.switchable && duplicated.length) {
    out.push({
      field: 'caseName',
      text: `Case 名 ${draft.caseName} 已被 #${duplicated[0].id} 使用：同名只会按优先级命中一条`
    })
  }
  if (draft.mode === 'business' && !rowsToJson(draft.queryRows) && !rowsToJson(draft.headerRows)
    && !(draft.bodyRows || []).some((row) => String(row?.name || '').trim())) {
    out.push({ field: 'mode', text: '「按业务字段」至少要有一个 Query、Header 或 Body 条件，否则它就变成了兜底' })
  }
  if (draft.mode === 'ip' && !draft.sourceIps.trim()) {
    out.push({ field: 'sourceIps', text: '请填写来源 IP 或 CIDR，例如 10.0.0.0/8' })
  }
  if (draft.mode === 'ip') {
    const ipError = ipSpecError(draft.sourceIps)
    if (ipError) out.push({ field: 'sourceIps', text: ipError })
  }
  const sequenceError = sequenceStepsError(draft.sequenceOn ? draft.sequence : null, draft.contentType)
  if (sequenceError) out.push({ field: 'sequence', text: sequenceError })
  const faultError = faultInjectionError(draft.faultInjection)
  if (faultError) out.push({ field: 'fault', text: faultError })
  if (!draft.sequenceOn && draft.responseBody && String(draft.contentType || '').includes('json')
    && !draft.responseBody.includes('{{')) {
    try {
      JSON.parse(draft.responseBody)
    } catch (error) {
      out.push({ field: 'responseBody', text: `响应体不是合法 JSON：${error.message}` })
    }
  }
  if (draft.switchable && activeFallback.value && activeFallback.value.id !== draft.id
    && Number(draft.priority) <= Number(activeFallback.value.priority)) {
    out.push({
      field: 'priority',
      text: `优先级需高于默认兜底（#${activeFallback.value.id} 是 ${activeFallback.value.priority}），否则前端点了没反应`
    })
  }
  if (!draft.switchable && draft.mode === 'fallback' && activeFallback.value && activeFallback.value.id !== draft.id) {
    out.push({
      field: 'mode',
      level: 'warn',
      text: `这个接口已有默认兜底 #${activeFallback.value.id}：两条无条件规则只会按优先级命中一条`
    })
  }
  return out
})
const draftBlocking = computed(() => draftProblems.value.some((problem) => problem.level !== 'warn'))
const draftProblem = (field) => draftProblems.value.find((problem) => problem.field === field && problem.level !== 'warn')
const draftWarning = (field) => draftProblems.value.find((problem) => problem.field === field && problem.level === 'warn')

/** 右栏「命中自检」：把弹窗里的表单读成平台会怎么答。 */
const draftPreview = computed(() => {
  const payload = buildDraftPayload()
  const probe = { ...payload, id: draft.id ?? -1 }
  const entry = describeCase(probe)
  const siblings = [...scopedRules.value.filter((rule) => rule.id !== draft.id), probe]
  const imp = caseImpact(entry, siblings, { environmentId: environmentId.value })
  return {
    entry,
    impact: imp,
    position: imp.order.findIndex((row) => row.id === probe.id) + 1,
    header: draft.switchable ? `${CASE_MARKER_HEADER}: ${suggestCaseName(draft.caseName) || '<Case 名>'}` : '',
    command: switchCommand({ key: `${probe.method} ${probe.path}`, method: probe.method, path: probe.path }, entry),
    curl: caseCurl({ method: probe.method, path: probe.path }, entry)
  }
})

/** The switch is on but the header value is missing, so the preview must not call it a fallback. */
const draftKindLabel = computed(() => {
  if (draft.switchable && !suggestCaseName(draft.caseName)) return '还没起 Case 名'
  return KIND_LABEL[draftPreview.value.entry.kind]
})

/** The dialog cannot show everything the platform supports; hand over to the full editor instead. */
function goFullEditor(rule) {
  if (!rule) return
  dialogVisible.value = false
  emit('edit-rule', rule)
}

function applyDefaultResponseStep() {
  if (!draft.sequence) return
  draft.sequence.steps.unshift({
    statusCode: Number(draft.statusCode) || 200,
    contentType: draft.contentType,
    responseBody: draft.responseBody || STEP_BODY,
    delayMs: 0,
    weight: 1
  })
}

function formatDraftBody() {
  const result = formatJsonText(draft.responseBody)
  draft.responseBody = result.text
  if (result.reason === 'invalid') ElMessage.warning('响应体不是合法 JSON，已保持原样')
  else if (result.reason === 'template') ElMessage.info('响应体含 {{模板变量}}，不做格式化')
  else if (!result.changed) ElMessage.info('响应体已经是格式化后的 JSON')
}

async function saveDraft(force = false) {
  if (draftBlocking.value) {
    dialogError.value = draftProblems.value.find((problem) => problem.level !== 'warn')?.text || '请先修正表单'
    ElMessage.warning(dialogError.value)
    return
  }
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止修改 Mock 规则')
    return
  }
  dialogSaving.value = true
  dialogError.value = ''
  const payload = buildDraftPayload()
  try {
    if (draft.id) await updateHttpRule(draft.id, payload, force)
    else await createHttpRule(props.projectId, payload, force)
    emit('changed')
    ElMessage.success(draft.switchable
      ? `已保存。前端切它：${switchCommand({ key: `${payload.method} ${payload.path}` }, { name: suggestCaseName(draft.caseName) })}`
      : '已保存')
    dialogVisible.value = false
  } catch (error) {
    if (error.response?.status === 409) {
      const conflicts = error.response.data?.conflicts || []
      const detail = conflicts.length
        ? conflicts.map((item) => `#${item.ruleId} ${item.name || ''}（${item.reason || '冲突'}）`).join('、')
        : error.response.data?.message || '平台提示规则冲突'
      const confirmed = await confirmAction(
        `平台认为这条规则会和已有规则冲突：${detail}。仍然保存会覆盖这层保护。`,
        '规则冲突',
        { type: 'warning', confirmButtonText: '仍然保存' }
      )
      if (confirmed) await saveDraft(true)
      return
    }
    dialogError.value = error.response?.data?.message || error.message || '保存失败'
  } finally {
    dialogSaving.value = false
  }
}

async function toggleCaseEnabled(entry) {
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止启用 Mock 规则')
    return
  }
  busyId.value = `toggle:${entry.id}`
  try {
    await updateHttpRule(entry.id, { ...entry.rule, enabled: !entry.enabled })
    emit('changed')
    ElMessage.success(entry.enabled ? `已停用 ${caseTitle(entry)}` : `已启用 ${caseTitle(entry)}`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '状态更新失败')
  } finally {
    busyId.value = ''
  }
}

async function removeCase(entry) {
  const ok = await confirmAction(
    `删除 Case「${caseTitle(entry)}」？它就是规则 #${entry.id}，删除后进回收站保留 30 天。`,
    '删除 Case',
    { type: 'warning' }
  )
  if (!ok) return
  busyId.value = `delete:${entry.id}`
  try {
    await deleteHttpRule(entry.id)
    if (activeCaseId.value === entry.id) activeCaseId.value = null
    emit('changed')
    ElMessage.success('已删除，可在回收站恢复')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '删除失败')
  } finally {
    busyId.value = ''
  }
}

async function batchSetEnabled(enabled) {
  const targets = pickedRules.value.filter((rule) => rule.enabled !== enabled)
  if (!targets.length) {
    ElMessage.info(`选中的规则已经是${enabled ? '启用' : '停用'}状态`)
    return
  }
  const ok = await confirmAction(
    `${enabled ? '启用' : '停用'} ${pickedKeys.value.length} 个接口下的 ${targets.length} 条规则？`,
    '按接口批量操作',
    { type: 'warning' }
  )
  if (!ok) return
  busyId.value = 'batch'
  try {
    for (const rule of targets) {
      await updateHttpRule(rule.id, { ...rule, enabled })
    }
    emit('changed')
    ElMessage.success('批量操作完成')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '批量操作中断，请刷新后核对')
  } finally {
    busyId.value = ''
  }
}

async function batchDelete() {
  const ok = await confirmAction(
    `删除 ${pickedKeys.value.length} 个接口下的 ${pickedRules.value.length} 条规则？批量删除不支持一键撤销。`,
    '按接口批量删除',
    { type: 'warning' }
  )
  if (!ok) return
  busyId.value = 'batch'
  try {
    for (const rule of pickedRules.value) {
      await deleteHttpRule(rule.id)
    }
    pickedKeys.value = []
    activeCaseId.value = null
    emit('changed')
    ElMessage.success('已删除')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '批量删除中断，请刷新后核对')
  } finally {
    busyId.value = ''
  }
}

/** Case-level batch operations only touch the Cases of the open interface and repaint from the server. */
async function batchCaseSetEnabled(enabled) {
  const targets = pickedCases.value.filter((entry) => entry.enabled !== enabled)
  if (!pickedCases.value.length) return
  if (!targets.length) {
    ElMessage.info(`选中的 Case 已经是${enabled ? '启用' : '停用'}状态`)
    return
  }
  const ok = await confirmAction(
    `${enabled ? '启用' : '停用'}所选 ${targets.length} 个 Case？`,
    enabled ? '批量启用 Case' : '批量停用 Case',
    { type: 'warning' }
  )
  if (!ok) return
  busyId.value = 'case-batch'
  try {
    for (const entry of targets) {
      await updateHttpRule(entry.id, { ...entry.rule, enabled })
    }
    clearCasePick()
    emit('changed')
    loadHitStats()
    ElMessage.success(`已${enabled ? '启用' : '停用'} ${targets.length} 个 Case`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '批量操作中断，请刷新后核对')
  } finally {
    busyId.value = ''
  }
}

async function batchCaseClone() {
  const targets = [...pickedCases.value]
  if (!targets.length) return
  const ok = await confirmAction(
    `将选中的 ${targets.length} 个 Case 各复制一份（默认停用），继续？`,
    '批量复制 Case',
    { type: 'info', confirmButtonText: '复制' }
  )
  if (!ok) return
  busyId.value = 'case-batch'
  let copied = 0
  let failure = null
  try {
    for (const entry of targets) {
      try {
        await cloneHttpRule(entry.id)
        copied += 1
      } catch (error) {
        failure = error
        break
      }
    }
  } finally {
    clearCasePick()
    busyId.value = ''
    emit('changed')
    loadHitStats()
  }
  if (failure) {
    ElMessage.error(failure.response?.data?.message || failure.message || '复制失败')
  }
  if (copied) ElMessage.success(`已复制 ${copied} 个 Case，副本默认停用`)
}

async function batchCaseDelete() {
  const targets = [...pickedCases.value]
  if (!targets.length) return
  const ok = await confirmAction(
    `删除所选 ${targets.length} 个 Case？批量删除不支持撤销，每条 Case 删除后进回收站保留 30 天。`,
    '批量删除 Case',
    { type: 'warning' }
  )
  if (!ok) return
  busyId.value = 'case-batch'
  try {
    for (const entry of targets) {
      await deleteHttpRule(entry.id)
    }
    if (targets.some((entry) => entry.id === activeCaseId.value)) activeCaseId.value = null
    clearCasePick()
    emit('changed')
    loadHitStats()
    ElMessage.success(`已删除 ${targets.length} 个 Case，可在回收站恢复`)
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '批量删除中断，请刷新后核对')
  } finally {
    busyId.value = ''
  }
}

async function resetSequence() {
  if (!activeCase.value?.sequence) return
  if (props.isProduction) {
    ElMessage.warning('生产环境禁止操作响应序列')
    return
  }
  const state = sequenceState.value
  const random = state?.mode === 'random' || activeCase.value?.sequence?.mode === 'random'
  const detail = state?.configured
    ? (random
      ? `当前已调用 ${state.calls} 次，按权重随机抽取（共 ${state.steps} 步）。`
      : `当前已调用 ${state.calls} 次，下一步第 ${state.nextStep} / ${state.steps} 步。`)
    : '平台还没有这条规则的调用计数。'
  const ok = await confirmAction(
    `${detail}${random ? '清零后下一次请求重新按权重抽取' : '清零后下一次请求从第 1 步开始'}；计数只在内存里，多实例部署时只清当前实例。`,
    random ? '重置加权随机计数' : '重置顺序序列计数',
    { type: 'warning', confirmButtonText: '清零' }
  )
  if (!ok) return
  sequenceLoading.value = true
  try {
    const { data } = await resetHttpRuleSequence(activeCase.value.id)
    sequenceState.value = data
    ElMessage.success('调用计数已清零')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '重置失败')
  } finally {
    sequenceLoading.value = false
  }
}

const sequenceRuleId = computed(() => (activeCase.value?.sequence ? activeCase.value.id : null))
watch(sequenceRuleId, async (id) => {
  sequenceState.value = null
  if (!id) return
  sequenceLoading.value = true
  try {
    const { data } = await getHttpRuleSequenceState(id)
    sequenceState.value = data
  } catch (error) {
    sequenceState.value = null
  } finally {
    sequenceLoading.value = false
  }
}, { immediate: true })

watch(() => activeEndpoint.value?.key, () => {
  pickedCaseIds.value = []
})

watch(() => props.rules, () => {
  // A reload/replace of the rule list drops Case-level selection and any interface key that no
  // longer exists, so a hidden selection never keeps a batch bar on screen.
  pickedCaseIds.value = []
  const alive = new Set(endpoints.value.map((entry) => entry.key))
  pickedKeys.value = pickedKeys.value.filter((key) => alive.has(key))
})

watch(() => props.environment?.id, () => {
  openKey.value = ''
  activeCaseId.value = null
  pickedKeys.value = []
  pickedCaseIds.value = []
  hitStats.value = null
  statsError.value = ''
  loadHitStats()
}, { immediate: true })

/** The bar's 刷新 keeps its old meaning (reload the rules) and now also re-reads the traffic. */
function refreshAll() {
  clearCasePick()
  emit('refresh')
  loadHitStats()
}
</script>

<template>
  <div class="ecw" data-testid="ecw-root">
    <div class="ecw-bar">
      <el-input
        v-model="keyword"
        size="small"
        clearable
        placeholder="搜索接口 / 规则名 / Case 名"
        class="ecw-search"
      >
        <template #prefix><PtIcon name="search" :size="14" /></template>
      </el-input>
      <el-checkbox v-model="onlyIssues" size="small">只看有提示的接口</el-checkbox>
      <div class="ecw-stats">
        <span>{{ stats.interfaces }} 个接口</span>
        <span class="ecw-dot" aria-hidden="true">·</span>
        <span>{{ stats.cases }} 个 Case</span>
        <span class="ecw-dot" aria-hidden="true">·</span>
        <span>{{ stats.switchable }} 个前端可切</span>
        <span class="ecw-dot" aria-hidden="true">·</span>
        <span data-testid="ecw-traffic-totals" :class="{ 'is-muted': usagePhase !== 'ready' && usagePhase !== 'empty' }">
          {{ trafficTotals }}
        </span>
        <el-tooltip v-if="orphanNote" content="合计只统计现存规则的命中，所以顶栏与下面卡片相加一致" placement="top">
          <span class="ecw-orphan" data-testid="ecw-traffic-orphan">{{ orphanNote }}</span>
        </el-tooltip>
        <button
          v-if="stats.issues"
          type="button"
          class="ecw-issue-link"
          @click="onlyIssues = true"
        >
          {{ stats.issues }} 个接口有注意项
        </button>
      </div>
      <div class="ecw-bar-actions">
        <el-button size="small" :loading="loading || statsLoading" @click="refreshAll">刷新</el-button>
        <el-button size="small" data-testid="ecw-add-case" :disabled="!activeEndpoint || isProduction" @click="openCreateCase(activeEndpoint)">
          新建 Case
        </el-button>
      </div>
    </div>

    <p class="ecw-lead">
      一个接口（method + path）下的多条规则就是它的多个 Case。业务代码不写任何 header：切 Case 由
      <code class="mono">mock.config.json</code> 或浏览器里的调试浮窗决定，平台用现有的 header 条件 + 优先级认领。
    </p>

    <p v-if="isProduction" class="ecw-lead ecw-prod-note">
      生产环境只读：新建 Case、切换、启停、删除都不可用。Case 在联调环境配好，再走发布流程带过来。
    </p>

    <div v-if="!endpoints.length" class="ecw-empty">
      <EmptyState
        title="当前环境还没有接口规则"
        description="建一条规则即有一个 Case；同一接口再建带条件的规则，就是可切换的第二个 Case。"
      >
        <template #actions>
          <el-button type="primary" :disabled="isProduction" @click="openCreateCase(null)">新建第一条 Case</el-button>
        </template>
      </EmptyState>
    </div>

    <div v-else class="ecw-grid" :class="{ 'has-side': Boolean(activeCase) }">
      <section class="ecw-col ecw-col-endpoints" aria-label="接口列表">
        <div class="ecw-col-head">
          <b>接口</b>
          <span class="muted">{{ visibleEndpoints.length }} / {{ endpoints.length }}</span>
          <label v-if="pickedKeys.length" class="ecw-pick-all">
            <el-checkbox
              :model-value="pickedKeys.length === visibleEndpoints.length"
              size="small"
              @change="pickedKeys = pickedKeys.length === visibleEndpoints.length ? [] : visibleEndpoints.map((entry) => entry.key)"
            >
              全选
            </el-checkbox>
          </label>
        </div>

        <div v-if="pickedKeys.length" class="ecw-batch" data-testid="ecw-batch">
          <span class="ecw-batch-count" data-testid="ecw-batch-count">
            已选 <b>{{ pickedKeys.length }}</b> 个接口 · <b>{{ pickedRules.length }}</b> 条规则
          </span>
          <div class="ecw-batch-actions">
            <el-button size="small" :disabled="isProduction" @click="batchSetEnabled(true)">启用所选</el-button>
            <el-button size="small" :disabled="isProduction" @click="batchSetEnabled(false)">停用所选</el-button>
            <el-button
              size="small"
              text
              type="danger"
              :disabled="isProduction"
              :loading="busyId === 'batch'"
              @click="batchDelete"
            >
              删除
            </el-button>
            <el-button size="small" text @click="pickedKeys = []">取消选择</el-button>
          </div>
        </div>

        <div class="ecw-endpoints-list">
          <div v-if="!visibleEndpoints.length" class="ecw-none">没有匹配的接口，换个关键词试试。</div>

          <button
            v-for="entry in concreteEndpoints"
            :key="entry.key"
            type="button"
            class="ep-card"
            data-testid="ecw-card"
            :class="{ 'is-active': activeEndpoint?.key === entry.key }"
            @click="pickEndpoint(entry)"
          >
            <span class="ep-card-top">
              <el-checkbox
                :model-value="pickedKeys.includes(entry.key)"
                size="small"
                class="ep-pick"
                @click.stop
                @change="toggleEndpoint(entry)"
              />
              <span class="ep-method" :class="`ep-method-${entry.method.toLowerCase()}`">{{ entry.method }}</span>
              <span class="ep-path mono">{{ entry.path }}</span>
            </span>
            <span class="ep-capsules">
              <PtBadge tone="neutral">{{ entry.cases.length }} Case</PtBadge>
              <PtBadge v-if="entry.switchableCount" tone="accent">{{ entry.switchableCount }} 可切</PtBadge>
              <PtBadge v-if="entry.hasFallback" tone="ok">有兜底</PtBadge>
              <PtBadge v-else tone="warn">无兜底</PtBadge>
              <PtBadge v-if="entry.liveCount < entry.cases.length" tone="neutral">
                {{ entry.cases.length - entry.liveCount }} 停用/过期
              </PtBadge>
              <PtBadge v-if="hitPill(entry)" :tone="hitPill(entry).tone" data-testid="ecw-card-hit">
                {{ hitPill(entry).text }}
              </PtBadge>
              <PtBadge
                v-if="cardFaultText(entry)"
                tone="danger"
                data-testid="ecw-card-fault"
                :title="`${windowLabel} 命中后被超时/断连故障注入拦截的次数`"
              >{{ cardFaultText(entry) }}</PtBadge>
            </span>
            <span v-if="entry.issues.length" class="ep-issue" :class="`ep-issue-${entry.issues[0].level}`">
              {{ entry.issues[0].text }}
            </span>
            <span class="ep-foot">
              <span>{{ entry.lastEditor || '未记录' }} · {{ relTime(entry.lastTouched) }}</span>
            </span>
          </button>

          <div v-if="wildcardEndpoints.length" class="ep-group">
            <div class="ep-group-head">
              <PtIcon name="alert" :size="13" />
              <span>通配接口 · 单独成卡</span>
              <small>路径含 <code class="mono">*</code> / <code class="mono">**</code> / <code class="mono">{id}</code>，一张卡覆盖多个真实 URL</small>
            </div>
            <button
              v-for="entry in wildcardEndpoints"
              :key="entry.key"
              type="button"
              class="ep-card is-wildcard"
              data-testid="ecw-card"
              :class="{ 'is-active': activeEndpoint?.key === entry.key }"
              @click="pickEndpoint(entry)"
            >
              <span class="ep-card-top">
                <el-checkbox
                  :model-value="pickedKeys.includes(entry.key)"
                  size="small"
                  class="ep-pick"
                  @click.stop
                  @change="toggleEndpoint(entry)"
                />
                <span class="ep-method" :class="`ep-method-${entry.method.toLowerCase()}`">{{ entry.method }}</span>
                <span class="ep-path mono">{{ entry.path }}</span>
                <PtBadge tone="warn">通配</PtBadge>
              </span>
              <span class="ep-capsules">
                <PtBadge tone="neutral">{{ entry.cases.length }} Case</PtBadge>
                <PtBadge v-if="entry.switchableCount" tone="accent">{{ entry.switchableCount }} 可切</PtBadge>
                <PtBadge v-if="hitPill(entry)" :tone="hitPill(entry).tone" data-testid="ecw-card-hit">
                  {{ hitPill(entry).text }}
                </PtBadge>
              </span>
              <span class="ep-issue ep-issue-info">
                具体请求命中哪条要看实际 path；改名或删规则前先确认没有真实路径依赖它
              </span>
            </button>
          </div>
        </div>
      </section>

      <section v-if="activeEndpoint" class="ecw-col ecw-col-cases" aria-label="Case 明细">
        <div class="ecw-col-head">
          <span class="ep-method" :class="`ep-method-${activeEndpoint.method.toLowerCase()}`">{{ activeEndpoint.method }}</span>
          <b class="mono ecw-head-path">{{ activeEndpoint.path }}</b>
          <el-button size="small" text @click="copyText(`${activeEndpoint.method} ${activeEndpoint.path}`, '接口')">复制</el-button>
        </div>

        <ul v-if="activeEndpoint.issues.length" class="ecw-issues">
          <li v-for="(issue, index) in activeEndpoint.issues" :key="index" :class="`ecw-issue-${issue.level}`">
            {{ issue.text }}
          </li>
        </ul>

        <div class="ecw-traffic" data-testid="ecw-traffic">
          <span class="ecw-traffic-text">{{ trafficText(activeEndpoint) }}</span>
          <el-button
            size="small"
            text
            type="primary"
            data-testid="ecw-trend"
            title="按小时 / 分钟看这个接口的命中、未命中与故障注入分布"
            @click="openEndpointTrend(activeEndpoint)"
          >
            时间趋势
          </el-button>
          <small v-if="missReasonText(activeEndpoint)" class="ecw-traffic-reasons mono">
            {{ missReasonText(activeEndpoint) }}
          </small>
          <!-- The card's own newest hit may carry a marker nobody owns; say it where the traffic is read. -->
          <small
            v-if="cardUsage(activeEndpoint)?.claim?.warning"
            class="ecw-traffic-claim mono"
            data-testid="ecw-card-claim"
            :title="`${windowLabel} 最近一次命中的 Case 归属`"
          >
            {{ cardUsage(activeEndpoint).claim.text }}
          </small>
          <el-button
            v-if="usageReady && cardUsage(activeEndpoint)?.misses"
            size="small"
            text
            type="primary"
            data-testid="ecw-traffic-logs"
            @click="openEndpointLogs(activeEndpoint)"
          >
            看未命中请求
          </el-button>
          <el-button size="small" text :loading="statsLoading" @click="loadHitStats">重新统计</el-button>
        </div>

        <div class="ecw-case-head">
          <div class="ecw-case-head-main">
            <span>Case（按平台命中顺序）</span>
            <span v-if="activeCases.length" class="ecw-case-pick-all">
              <el-checkbox
                :model-value="caseAllPicked"
                :indeterminate="casePartPicked"
                size="small"
                data-testid="ecw-case-pick-all"
                @change="toggleAllCases"
              >
                全选
              </el-checkbox>
            </span>
          </div>
          <el-button
            size="small"
            text
            type="primary"
            :disabled="isProduction"
            @click="openCreateCase(activeEndpoint)"
          >
            <PtIcon name="plus" :size="13" /> 加一个 Case
          </el-button>
        </div>

        <div v-if="pickedCases.length" class="ecw-batch ecw-case-batch" data-testid="ecw-case-batch">
          <span class="ecw-batch-count" data-testid="ecw-case-batch-count">
            已选 <b>{{ pickedCases.length }}</b> 个 Case
          </span>
          <div class="ecw-batch-actions">
            <el-button
              size="small"
              :disabled="isProduction"
              :loading="busyId === 'case-batch'"
              @click="batchCaseSetEnabled(true)"
            >
              启用所选
            </el-button>
            <el-button
              size="small"
              :disabled="isProduction"
              :loading="busyId === 'case-batch'"
              @click="batchCaseSetEnabled(false)"
            >
              停用所选
            </el-button>
            <el-button size="small" :disabled="isProduction" @click="batchCaseClone">复制为新 Case</el-button>
            <el-button
              size="small"
              text
              type="danger"
              :disabled="isProduction"
              :loading="busyId === 'case-batch'"
              data-testid="ecw-case-batch-delete"
              @click="batchCaseDelete"
            >
              删除
            </el-button>
            <el-button size="small" text data-testid="ecw-case-batch-cancel" @click="clearCasePick">取消选择</el-button>
          </div>
        </div>

        <article
          v-for="entry in activeEndpoint.cases"
          :key="entry.id"
          class="case-row"
          data-testid="ecw-case-row"
          :class="{ 'is-active': activeCase?.id === entry.id, 'is-off': !entry.live }"
          :aria-expanded="activeCase?.id === entry.id"
          @click="selectCase(entry)"
        >
          <div class="case-row-top">
            <el-checkbox
              :model-value="pickedCaseIds.includes(entry.id)"
              size="small"
              class="case-pick"
              data-testid="ecw-case-pick"
              @click.stop
              @change="toggleCasePick(entry)"
            />
            <span class="case-name">{{ caseTitle(entry) }}</span>
            <PtBadge :tone="KIND_TONE[entry.kind]">{{ KIND_LABEL[entry.kind] }}</PtBadge>
            <PtBadge v-if="!entry.enabled" tone="neutral">已停用</PtBadge>
            <PtBadge v-else-if="entry.expired" tone="danger">已过期</PtBadge>
            <PtBadge v-if="entry.sequence" tone="purple">{{ entry.sequence.steps }} 步序列</PtBadge>
            <PtBadge
              v-if="entry.fault"
              tone="danger"
              data-testid="ecw-case-fault"
              :title="`故障注入：${describeFault(entry.fault)}`"
            >{{ faultBadgeText(entry.fault) }}</PtBadge>
            <PtBadge v-if="hasAdvancedConditions(entry.rule)" tone="neutral">含高级条件</PtBadge>
            <span class="case-row-meta mono">#{{ entry.id }} · pri {{ entry.priority }} · {{ entry.statusCode }}</span>
          </div>

          <div v-if="entry.conditions.length" class="case-conds">
            <span v-for="(cond, index) in entry.conditions.slice(0, 4)" :key="index" class="case-cond">
              <i>{{ CONDITION_LABEL[cond.kind] || cond.kind }}</i>
              <code class="mono" data-testid="ecw-case-cond">{{ cond.field }} {{ markerConditionText(cond) }}</code>
            </span>
            <span v-if="entry.conditions.length > 4" class="case-cond">+{{ entry.conditions.length - 4 }}</span>
          </div>
          <div v-else-if="entry.kind === 'fallback'" class="case-conds">
            <span class="case-cond"><i>无条件</i><code class="mono">任何未选中其它 Case 的请求</code></span>
          </div>

          <div class="case-hit" :class="{ 'is-quiet': !caseUsage(entry) }" data-testid="ecw-case-hit">
            <span class="case-hit-state">{{ hitText(entry) }}</span>
            <span
              v-if="caseUsage(entry)?.faults"
              class="case-hit-fault mono"
              data-testid="ecw-case-fault"
              :title="`${windowLabel} 命中后被超时/断连拦截 ${caseUsage(entry).faults} 次`"
            >其中 {{ caseUsage(entry).faults }} 次被故障注入</span>
            <button
              v-if="hitEvidence(entry)"
              type="button"
              class="case-hit-evidence mono"
              data-testid="ecw-case-evidence"
              :title="`${windowLabel} 最近一次请求，点开看日志详情`"
              @click.stop="openCaseLogs(entry)"
            >
              {{ hitEvidence(entry) }}
            </button>
            <el-button
              v-if="usageReady && caseUsage(entry)"
              size="small"
              text
              type="primary"
              @click.stop="openCaseLogs(entry)"
            >
              看证据
            </el-button>
            <el-button
              v-if="caseUsage(entry)"
              size="small"
              text
              data-testid="ecw-case-trend"
              title="按小时 / 分钟看这条 Case 的命中与故障分布"
              @click.stop="openCaseTrend(entry)"
            >
              趋势
            </el-button>
            <!-- A marker that was sent but never claimed is the one hit reading that a 200 cannot show. -->
            <span
              v-if="hitClaim(entry).warning"
              class="case-hit-claim"
              data-testid="ecw-case-claim"
              :title="`${windowLabel} 最近一次请求的 Case 归属`"
            >
              {{ hitClaim(entry).text }}
            </span>
          </div>

          <div class="case-actions" @click.stop>
            <el-button
              v-if="entry.switchable"
              size="small"
              text
              type="primary"
              @click="copyText(switchCommand(activeEndpoint, entry), '切换命令')"
            >
              复制切换命令
            </el-button>
            <el-button
              size="small"
              text
              :disabled="isProduction && entry.enabled"
              @click="toggleCaseEnabled(entry)"
            >
              {{ entry.enabled ? '停用' : '启用' }}
            </el-button>
            <el-button size="small" text @click="openEditCase(entry)">编辑</el-button>
            <el-button
              size="small"
              text
              data-testid="ecw-case-impact"
              title="谁在依赖这条规则：场景引用、同接口接管规则、近期流量"
              @click="emit('open-impact', entry.rule)"
            >影响范围</el-button>
            <el-button size="small" text @click="cloneCase(entry)">复制为新 Case</el-button>
            <el-button size="small" text @click="emit('edit-rule', entry.rule)">完整编辑器</el-button>
            <el-button size="small" text type="danger" :disabled="isProduction" @click="removeCase(entry)">删除</el-button>
          </div>
        </article>
      </section>

      <div v-if="activeCase" class="ecw-side-scrim" aria-hidden="true" @click="closeCasePanel" />
      <section v-if="activeCase" class="ecw-col ecw-col-side" aria-label="自检与影响面" data-testid="ecw-side">
        <div class="ecw-col-head">
          <b class="ecw-side-title">{{ caseTitle(activeCase) }}</b>
          <el-button
            size="small"
            text
            class="ecw-side-close"
            data-testid="ecw-side-close"
            title="收起详情（Esc）"
            @click="closeCasePanel"
          >
            关闭
          </el-button>
        </div>

        <div class="side-block">
          <div class="side-title">选它会怎样</div>
          <p v-if="activeCase.switchable" class="side-text">
            SDK 会带上 <code class="mono">{{ CASE_MARKER_HEADER }}: {{ activeCase.name }}</code>，
            平台按优先级先匹配这条规则。
          </p>
          <p v-else-if="activeCase.kind === 'business'" class="side-text">
            它按调用方真实请求的业务字段命中，<b>前端点不了</b>；要让某人手动切，请编辑它并打开
            「前端可手动切到该 Case」。
          </p>
          <p v-else-if="activeCase.kind === 'any'" class="side-text">
            它匹配 <code class="mono">{{ CASE_MARKER_HEADER }}</code> 的任意值（<code class="mono">*</code>），
            所以无法给出固定 Case 名，前端也点不到它。
          </p>
          <p v-else class="side-text">
            这是没选 Case 时的答案。若它是停用的，未命中的请求会返回 404 <code class="mono">NO_RULE</code>，
            不会自动透传真实后端。
          </p>
          <button
            v-if="activeCase.switchable"
            type="button"
            class="side-command"
            data-testid="ecw-switch-command"
            title="点击复制，粘到浏览器控制台；只影响当前标签页"
            @click="copyText(switchCommand(activeEndpoint, activeCase), '切换命令')"
          >
            <code class="mono">{{ switchCommand(activeEndpoint, activeCase) }}</code>
            <small>点击复制 · 只影响当前标签页</small>
          </button>
          <div class="side-actions">
            <el-button size="small" @click="copyText(caseCurl(activeEndpoint, activeCase), 'curl')">curl</el-button>
            <el-button size="small" @click="emit('open-rule', activeCase.rule)">查看规则</el-button>
            <el-button
              size="small"
              data-testid="ecw-side-impact"
              @click="emit('open-impact', activeCase.rule)"
            >影响范围</el-button>
          </div>

          <template v-if="caseExample">
            <div class="side-title side-example-title">这样调应该会命中它</div>
            <pre class="side-example mono" data-testid="ecw-example-curl">{{ caseExample.curl }}</pre>
            <p
              v-for="(note, index) in caseExample.notes"
              :key="`${index}-${note}`"
              class="side-text ecw-example-note"
              data-testid="ecw-example-note"
            >
              {{ note }}
            </p>
            <div class="side-actions">
              <el-button
                size="small"
                type="primary"
                plain
                data-testid="ecw-trial-hit"
                :loading="trial.running"
                :disabled="!caseExample.runnable"
                @click="trialCaseHit"
              >
                在线试一下命中谁
              </el-button>
              <el-button size="small" @click="copyText(caseExample.curl, '示例 curl')">复制示例</el-button>
            </div>
            <p v-if="trial.error" class="side-text ecw-example-note">{{ trial.error }}</p>
            <p
              v-else-if="trial.result"
              class="side-text"
              :class="trial.result.ok ? 'ecw-trial-ok' : 'ecw-trial-miss'"
              data-testid="ecw-trial-result"
            >
              <b>{{ trial.result.text }}</b>
            </p>
            <p v-else class="side-text">
              还没试：会按上面的示例向平台发一次真实请求，只读命中证据头，不改任何数据。
            </p>
          </template>
        </div>

        <div class="side-block">
          <div class="side-title">改这个 Case 会影响谁</div>
          <ol class="impact-order">
            <li
              v-for="row in impact.order"
              :key="`${row.id}-${row.order}`"
              :class="{ 'is-self': row.id === activeCase.id }"
            >
              <span class="impact-no">{{ row.order }}</span>
              <span class="impact-name">{{ row.name || `#${row.id}` }}</span>
              <span class="impact-pri mono">pri {{ row.priority }}</span>
            </li>
          </ol>
          <p v-if="impact.shades.length" class="side-text">
            它当前盖住 {{ impact.shades.length }} 条更低优先级的规则：
            <b>{{ impact.shades.map((row) => row.name || `#${row.id}`).join('、') }}</b>。
            这些规则仍会响应只满足自身条件的请求。
          </p>
          <p v-else class="side-text">它没有遮蔽其它规则。</p>
          <p v-if="impact.nextIfDisabled" class="side-text">
            停用后由 <b>{{ impact.nextIfDisabled.name || `#${impact.nextIfDisabled.id}` }}</b>
            （pri {{ impact.nextIfDisabled.priority }}）接手；没有兜底时未命中的请求会 404。
          </p>
          <p v-else class="side-text">停用后这个接口可能没有可用答案（404 <code class="mono">NO_RULE</code>）。</p>
          <div class="side-usage" data-testid="ecw-usage">
            <div class="side-usage-head">
              <span class="side-text">
                {{ windowLabel }} 命中：
                <b v-if="usagePhase === 'loading'">正在统计…</b>
                <b v-else-if="usagePhase !== 'ready' && usagePhase !== 'empty'">未统计</b>
                <b v-else-if="impact.usage">{{ impact.usage.hits }} 次</b>
                <b v-else>无</b>
              </span>
              <el-button size="small" text :loading="statsLoading" @click="loadHitStats">重新统计</el-button>
            </div>
            <p v-if="usagePhase === 'error'" class="side-text">
              {{ statsError }}。这里不编造数字，可在调用日志里按规则查看。
            </p>
            <p v-else-if="usagePhase === 'loading'" class="side-text">正在按环境汇总调用日志…</p>
            <p v-else-if="usagePhase === 'idle'" class="side-text">还没读到统计，点「重新统计」。</p>
            <template v-else-if="impact.usage">
              <p class="side-text">
                最近一次 {{ relTime(impact.usage.lastHitAt) }}，由
                <b>{{ impact.usage.lastRuleName || caseTitle(activeCase) }}</b> 回答。
              </p>
              <p v-if="impact.usage.faults" class="side-text ecw-side-fault" data-testid="ecw-side-fault">
                {{ windowLabel }} 有 <b>{{ impact.usage.faults }} 次命中被故障注入拦截</b>（超时 / 断连）：
                请求确实命中了规则，但调用方没拿到正常响应。
              </p>
              <dl class="usage-evidence" data-testid="ecw-usage-evidence">
                <div v-if="impact.usage.lastRequestPath">
                  <dt>请求</dt>
                  <dd class="mono">
                    {{ `${impact.usage.lastRequestMethod || ''} ${impact.usage.lastRequestPath}`.trim()
                      + (impact.usage.lastRequestQuery ? `?${impact.usage.lastRequestQuery}` : '') }}
                  </dd>
                </div>
                <div v-if="impact.usage.lastCaseHeader">
                  <dt>Case 头</dt>
                  <dd class="mono">{{ CASE_MARKER_HEADER }}: {{ impact.usage.lastCaseHeader }}</dd>
                </div>
                <div v-if="activeCaseClaim.state !== 'none'">
                  <dt>是否认领</dt>
                  <dd class="mono" :class="{ 'is-warn': activeCaseClaim.warning }" data-testid="ecw-usage-claim">
                    {{ activeCaseClaim.text }}
                  </dd>
                </div>
                <div v-if="impact.usage.lastStatus">
                  <dt>状态</dt><dd class="mono">{{ impact.usage.lastStatus }}</dd>
                </div>
                <div v-if="impact.usage.lastDurationMs != null">
                  <dt>耗时</dt><dd class="mono">{{ impact.usage.lastDurationMs }} ms</dd>
                </div>
                <div v-if="lastHitFault">
                  <dt>最近一次</dt>
                  <dd class="mono" data-testid="ecw-usage-fault">
                    是{{ lastHitFault.label }}注入，调用方没拿到响应体
                  </dd>
                </div>
                <div v-if="impact.usage.lastTraceId">
                  <dt>trace</dt><dd class="mono">{{ impact.usage.lastTraceId }}</dd>
                </div>
              </dl>
              <p class="side-text usage-note">
                只展示平台已记录的摘要字段，不含请求/响应体；完整内容在调用日志里。
              </p>
              <div class="side-actions">
                <el-button size="small" @click="openCaseLogs(activeCase)">在日志中查看</el-button>
                <el-button
                  v-if="impact.usage.faults"
                  size="small"
                  type="danger"
                  plain
                  data-testid="ecw-side-fault-logs"
                  @click="emit('open-logs', { ruleId: activeCase.id, fault: true })"
                >只看故障注入</el-button>
                <el-button size="small" data-testid="ecw-side-trend" @click="openCaseTrend(activeCase)">时间趋势</el-button>
              </div>
            </template>
            <p v-else class="side-text">
              {{ windowLabel }} 无命中。
              <small>没命中不代表这个 Case 坏了，多半是近期没人调；接口整体的流量与未命中看下面。</small>
            </p>
          </div>
        </div>

        <div v-if="activeCase.sequence" class="side-block">
          <div class="side-title">{{ activeCase.sequence.mode === 'random' ? '加权随机响应' : '顺序序列' }}</div>
          <p class="side-text">
            {{ sequenceState?.configured
              ? (sequenceState.mode === 'random'
                ? `已调用 ${sequenceState.calls} 次 · 按权重随机抽取`
                : `已调用 ${sequenceState.calls} 次 · 下一步第 ${sequenceState.nextStep} / ${sequenceState.steps} 步`)
              : (sequenceLoading ? '正在读取调用计数…' : '尚未产生调用计数') }}
          </p>
          <ul class="side-limits">
            <li v-for="(limit, index) in SEQUENCE_LIMITS" :key="index">{{ limit }}</li>
          </ul>
          <div class="side-actions">
            <el-button size="small" :loading="sequenceLoading" :disabled="isProduction" @click="resetSequence">
              计数清零
            </el-button>
            <el-button size="small" @click="emit('edit-rule', activeCase.rule)">编辑步骤</el-button>
          </div>
        </div>

        <div class="side-block">
          <div class="side-title">SDK 侧还差什么</div>
          <p class="side-text">
            前端项目要 <code class="mono">enabled: true</code> 且在开发许可内；路径要落在
            <code class="mono">mock.config.json</code> 的 <code class="mono">paths</code> 白名单里；
            平台规则的环境 code 必须是 <code class="mono">{{ environmentCode || '<env>' }}</code>。
          </p>
          <el-button size="small" @click="emit('open-rule', activeCase.rule)">前端接入自检</el-button>
        </div>
      </section>
    </div>

    <el-dialog
      v-model="dialogVisible"
      data-testid="ecw-dialog"
      :title="draft.id ? `编辑 Case · ${draft.caseName || draft.name || `#${draft.id}`}` : '新建 Case'"
      width="920px"
      top="6vh"
      append-to-body
      class="ecw-dialog"
    >
      <div class="dlg-grid">
        <div class="dlg-form">
          <div class="dlg-field">
            <label>接口</label>
            <div class="dlg-inline">
              <el-select v-model="draft.method" size="small" class="dlg-method">
                <el-option v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']" :key="m" :label="m" :value="m" />
              </el-select>
              <el-input v-model="draft.path" size="small" class="mono" placeholder="/api/pay" :disabled="Boolean(draft.id)" />
            </div>
            <small v-if="draftProblem('path')" class="dlg-err">{{ draftProblem('path').text }}</small>
            <small v-else-if="draft.id" class="dlg-hint">路径是接口的身份，改路径等于换一个接口；需要改请走完整编辑器。</small>
          </div>

          <div class="dlg-field">
            <label>Case 怎么命中</label>
            <div class="dlg-modes">
              <button
                v-for="mode in MODES"
                :key="mode.value"
                type="button"
                class="dlg-mode"
                :class="{ 'is-on': draft.mode === mode.value }"
                @click="pickMode(mode.value)"
              >
                <b>{{ mode.label }}</b>
                <span>{{ mode.hint }}</span>
              </button>
            </div>
            <small v-if="draftProblem('mode')" class="dlg-err">{{ draftProblem('mode').text }}</small>
            <small v-else-if="draftWarning('mode')" class="dlg-warn">{{ draftWarning('mode').text }}</small>
          </div>

          <div v-if="draft.mode === 'business'" class="dlg-field">
            <label>业务字段条件（Query）</label>
            <div v-for="(row, index) in draft.queryRows" :key="index" class="dlg-row">
              <el-input v-model="row.name" size="small" placeholder="字段名，如 tier" />
              <el-input v-model="row.value" size="small" placeholder="值，如 vip" />
              <el-button size="small" text @click="draft.queryRows.splice(index, 1)">删除</el-button>
            </div>
            <el-button size="small" text type="primary" @click="draft.queryRows.push({ name: '', value: '' })">
              <PtIcon name="plus" :size="13" /> 加一个字段
            </el-button>
          </div>

          <div v-if="draft.mode === 'business'" class="dlg-field">
            <label>业务字段条件（Body）</label>
            <div v-for="(row, index) in draft.bodyRows" :key="index" class="dlg-row" data-testid="ecw-body-row">
              <el-input v-model="row.name" size="small" placeholder="字段名，支持 user.level" />
              <el-select v-model="row.operator" size="small" class="dlg-op" :aria-label="`第 ${index + 1} 个 Body 条件的读法`">
                <el-option label="等于" value="equals" />
                <el-option label="包含" value="contains" />
                <el-option label="只要存在" value="exists" />
              </el-select>
              <el-input
                v-model="row.value"
                size="small"
                placeholder="值，如 3"
                :disabled="row.operator === 'exists'"
              />
              <el-button size="small" text @click="draft.bodyRows.splice(index, 1)">删除</el-button>
            </div>
            <el-button
              size="small"
              text
              type="primary"
              data-testid="ecw-add-body"
              @click="draft.bodyRows.push({ name: '', operator: 'equals', value: '' })"
            >
              <PtIcon name="plus" :size="13" /> 加一个 Body 字段
            </el-button>
            <small class="dlg-hint">
              调用方请求体带上这些字段就会命中该 Case；正则、取反等复杂读法请在规则编辑器的高级条件里配置。
            </small>
          </div>

          <div v-if="draft.mode === 'ip'" class="dlg-field">
            <label>来源 IP / CIDR</label>
            <el-input v-model="draft.sourceIps" size="small" class="mono" placeholder="10.0.0.0/8, 192.168.1.5" />
            <small v-if="draftProblem('sourceIps')" class="dlg-err">{{ draftProblem('sourceIps').text }}</small>
            <small v-else class="dlg-hint">多个用逗号分隔。调用方身份由平台从连接里取，比业务字段更难伪造。</small>
          </div>

          <div class="dlg-field">
            <label class="dlg-switch-line">
              <el-switch v-model="draft.switchable" size="small" :disabled="isProduction" />
              <span>前端可手动切到该 Case</span>
            </label>
            <div v-if="draft.switchable" class="dlg-inline">
              <el-input v-model="draft.caseName" size="small" class="mono" placeholder="card-declined" data-testid="ecw-case-name" />
              <code class="mono dlg-preview">{{ CASE_MARKER_HEADER }}: {{ suggestCaseName(draft.caseName) || '<Case 名>' }}</code>
            </div>
            <small v-if="draftProblem('caseName')" class="dlg-err">{{ draftProblem('caseName').text }}</small>
            <small v-else-if="draftWarning('caseName')" class="dlg-warn">{{ draftWarning('caseName').text }}</small>
            <small v-else class="dlg-hint">
              {{ draft.switchable
                ? '打开后 SDK 的调试浮窗才会把它列成可点选项；关闭时它只是普通条件规则。'
                : '关闭后前端看不到这个 Case，只能靠业务字段命中。' }}
            </small>
          </div>

          <div class="dlg-field">
            <label>响应</label>
            <div class="dlg-inline">
              <el-input-number v-model="draft.statusCode" size="small" :min="100" :max="599" controls-position="right" />
              <el-select v-model="draft.contentType" size="small" class="dlg-ct">
                <el-option label="application/json" value="application/json" />
                <el-option label="text/plain" value="text/plain" />
                <el-option label="text/html" value="text/html" />
                <el-option label="application/xml" value="application/xml" />
              </el-select>
              <el-input-number v-model="draft.delayMs" size="small" :min="0" :max="60000" :step="100" controls-position="right" />
              <span class="dlg-unit">ms 延迟</span>
            </div>
            <el-input
              v-model="draft.responseBody"
              type="textarea"
              :rows="6"
              size="small"
              class="mono dlg-body"
              :disabled="draft.sequenceOn"
              placeholder='{"ok": true}'
            />
            <div class="dlg-inline-tail">
              <el-button size="small" text :disabled="draft.sequenceOn" @click="formatDraftBody">格式化 JSON</el-button>
              <small v-if="draftProblem('responseBody')" class="dlg-err">{{ draftProblem('responseBody').text }}</small>
            </div>
          </div>

          <div class="dlg-field">
            <label>响应方式</label>
            <div class="dlg-fault-presets" role="group" aria-label="响应方式预设">
              <button
                v-for="preset in RESPONSE_PRESETS"
                :key="preset.value"
                type="button"
                class="dlg-fault-preset"
                :class="{ 'is-active': draftResponsePreset === preset.value }"
                :aria-pressed="draftResponsePreset === preset.value"
                :title="preset.hint"
                :disabled="isProduction"
                :data-testid="`case-response-${preset.value}`"
                @click="applyDraftResponsePreset(preset.value)"
              >
                {{ preset.label }}
              </button>
            </div>
            <div v-if="draftResponsePreset === 'slow'" class="dlg-inline dlg-fault-detail">
              <el-input-number
                v-model="draftSlowSeconds"
                size="small"
                :min="0"
                :max="60"
                :step="0.5"
                :precision="2"
                controls-position="right"
                :disabled="isProduction"
                data-testid="case-slow-seconds"
              />
              <span class="dlg-unit">秒后再返回（{{ draft.delayMs || 0 }} ms）</span>
            </div>
            <div v-else-if="draftResponsePreset === 'timeout'" class="dlg-inline dlg-fault-detail">
              <el-input-number
                v-model="draftTimeoutHoldMs"
                size="small"
                :min="MIN_FAULT_HOLD_MS"
                :max="MAX_FAULT_HOLD_MS"
                :step="1000"
                controls-position="right"
                :disabled="isProduction"
                data-testid="case-timeout-hold"
              />
              <span class="dlg-unit">ms 挂起后中断连接</span>
            </div>
            <small v-if="draftProblem('fault')" class="dlg-err">{{ draftProblem('fault').text }}</small>
            <small v-else class="dlg-hint">
              {{ draftFaultHint }} 只有切到这个 Case 的请求会中招，其他 Case 和未命中的请求完全不受影响；
              故障发生在「命中之后、返回之前」，所以序列照常前进一步、日志照常记为命中。默认「正常」，生产环境禁止。
            </small>
          </div>

          <div class="dlg-field">
            <label class="dlg-switch-line">
              <el-switch
                :model-value="draft.sequenceOn"
                size="small"
                :disabled="isProduction"
                @change="toggleSequence"
              />
              <span>按顺序序列（同一 Case 依次或按权重返回不同响应）</span>
            </label>
            <div v-if="draft.sequenceOn" class="dlg-seq">
              <el-radio-group v-model="draft.sequence.mode" size="small" @change="onSequenceModeChange">
                <el-radio-button value="last">走完停在最后一步</el-radio-button>
                <el-radio-button value="loop">循环</el-radio-button>
                <el-radio-button value="random">加权随机</el-radio-button>
              </el-radio-group>
              <div v-for="(step, index) in draft.sequence.steps" :key="index" class="dlg-seq-step">
                <span class="dlg-seq-no">{{ index + 1 }}</span>
                <el-input-number v-model="step.statusCode" size="small" :min="100" :max="599" controls-position="right" />
                <el-input-number
                  v-if="draft.sequence.mode === 'random'"
                  v-model="step.weight"
                  size="small"
                  :min="1"
                  :max="1000"
                  controls-position="right"
                  title="权重 1-1000，越大越常返回"
                />
                <el-input v-model="step.responseBody" size="small" class="mono" placeholder='{"step": 1}' />
                <el-button size="small" text @click="removeSequenceStep(index)">删除</el-button>
              </div>
              <div class="dlg-inline-tail">
                <el-button size="small" text type="primary" :disabled="draft.sequence.steps.length >= 20" @click="addSequenceStep">
                  <PtIcon name="plus" :size="13" /> 加一步
                </el-button>
                <el-button
                  v-if="draft.responseBody.trim()"
                  size="small"
                  text
                  title="把上面填写的单个响应插到序列最前面"
                  @click="applyDefaultResponseStep"
                >
                  用当前响应作为第 1 步
                </el-button>
              </div>
              <small v-if="draftProblem('sequence')" class="dlg-err">{{ draftProblem('sequence').text }}</small>
              <ul class="dlg-limits">
                <li v-for="(limit, index) in SEQUENCE_LIMITS" :key="index">{{ limit }}</li>
              </ul>
            </div>
            <small v-else class="dlg-hint">
              顺序/随机场景不是 Case：一次调用依次或按权重返回多个响应之一，继续用平台的 responseSequence，不需要切 Case。
            </small>
          </div>

          <el-collapse v-model="advancedPanels" class="dlg-adv">
            <el-collapse-item title="高级：Header 条件、优先级、有效期" name="headers">
              <div class="dlg-field">
                <label>额外的 Header 条件（不含 Case 标记）</label>
                <div v-for="(row, index) in draft.headerRows" :key="index" class="dlg-row">
                  <el-input v-model="row.name" size="small" class="mono" placeholder="X-Tenant" />
                  <el-input v-model="row.value" size="small" class="mono" placeholder="值；留空表示只要存在该头" />
                  <el-button size="small" text @click="draft.headerRows.splice(index, 1)">删除</el-button>
                </div>
                <el-button size="small" text type="primary" @click="draft.headerRows.push({ name: '', value: '', exists: false })">
                  <PtIcon name="plus" :size="13" /> 加一个头
                </el-button>
              </div>
              <div class="dlg-field">
                <label>优先级 / 有效期 / 启用</label>
                <div class="dlg-inline">
                  <el-input-number v-model="draft.priority" size="small" :min="0" :max="9999" controls-position="right" />
                  <span class="dlg-unit">越大越先命中</span>
                  <el-select v-model="draft.expiry" size="small" class="dlg-expiry">
                    <el-option
                      v-for="option in draft.id ? EXPIRY_OPTIONS_WITH_KEEP : EXPIRY_OPTIONS"
                      :key="option.value"
                      :label="option.label"
                      :value="option.value"
                    />
                  </el-select>
                  <el-switch v-model="draft.enabled" size="small" :disabled="isProduction" />
                  <span class="dlg-unit">启用</span>
                </div>
                <small v-if="draftProblem('priority')" class="dlg-err">{{ draftProblem('priority').text }}</small>
              </div>
              <div class="dlg-field">
                <label>规则名</label>
                <el-input v-model="draft.name" size="small" :placeholder="autoCaseName()" />
              </div>
            </el-collapse-item>
            <el-collapse-item title="本期不做：权重 / 概率、路径参数条件" name="later">
              <el-input size="small" placeholder="按权重随机分流" disabled />
              <el-input size="small" placeholder="路径参数 {id} = 1 时命中" disabled />
              <small class="dlg-hint">
                这两项目前只到「待核对」：平台没有对应的命中实现，界面不承诺一个后端做不到的能力。
                需要请按接口提需求，不要在这里填。
              </small>
            </el-collapse-item>
          </el-collapse>

          <p v-if="dialogError" class="dlg-err dlg-error">{{ dialogError }}</p>
        </div>

        <aside class="dlg-check" data-testid="ecw-self-check">
          <div class="side-title">命中自检</div>
          <p class="side-text">
            保存后它会成为
            <b>{{ draftKindLabel }}</b>
            <span v-if="draftPreview.position"> · 在本接口命中顺序第 {{ draftPreview.position }} 位</span>
          </p>
          <p v-if="draftPreview.header" class="mono dlg-marker">{{ draftPreview.header }}</p>
          <ol class="impact-order">
            <li
              v-for="row in draftPreview.impact.order"
              :key="`${row.id}-${row.order}`"
              :class="{ 'is-self': row.id === (draft.id ?? -1) }"
            >
              <span class="impact-no">{{ row.order }}</span>
              <span class="impact-name">{{ row.name || `#${row.id}` }}</span>
              <span class="impact-pri mono">{{ row.priority }}</span>
            </li>
          </ol>
          <p v-if="draftPreview.impact.shades.length" class="side-text">
            会盖住 {{ draftPreview.impact.shades.length }} 条更低优先级规则（条件重叠时）。
          </p>
          <div v-if="draftProblems.length" class="dlg-problems">
            <div
              v-for="(problem, index) in draftProblems"
              :key="index"
              class="dlg-problem"
              :class="problem.level === 'warn' ? 'is-warn' : 'is-err'"
            >
              {{ problem.text }}
            </div>
          </div>
          <p v-else class="side-text dlg-ok">
            <PtIcon name="check" :size="13" /> 没有发现问题。前端切它：
          </p>
          <pre v-if="!draftBlocking" class="dlg-code">{{ draftPreview.command }}</pre>
          <el-button v-if="!draftBlocking" size="small" text @click="copyText(draftPreview.command, '切换命令')">复制命令</el-button>
          <el-button v-if="draft.original" size="small" text @click="goFullEditor(draft.original)">
            需要 Body 匹配 / 结构化条件 / 目标服务？去完整编辑器
          </el-button>
        </aside>
      </div>

      <template #footer>
        <span class="dlg-foot-hint">
          写入的是普通规则：{{ CASE_MARKER_HEADER }} 头条件 + 优先级，平台侧阶段 1 零改动。
        </span>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button
          type="primary"
          data-testid="ecw-save"
          :loading="dialogSaving"
          :disabled="draftBlocking || !projectId || isProduction"
          @click="saveDraft(false)"
        >
          {{ draft.id ? '保存 Case' : '创建 Case' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ecw {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-3);
}

.ecw-bar {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
}

.ecw-search {
  width: 260px;
}

.ecw-stats {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
}

.ecw-dot {
  color: var(--pt-text-disabled);
}

.ecw-issue-link {
  border: 0;
  background: none;
  padding: 0;
  cursor: pointer;
  color: var(--pt-warn-text);
  font-size: var(--pt-font-xs);
  text-decoration: underline;
}

.ecw-bar-actions {
  margin-left: auto;
  display: flex;
  gap: var(--pt-space-2);
}

.ecw-lead {
  margin: 0;
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.ecw-prod-note {
  color: var(--pt-warn-text);
}

.ecw-empty {
  padding: var(--pt-space-6) 0;
}

.ecw-grid {
  display: grid;
  grid-template-columns: clamp(400px, 30vw, 520px) minmax(0, 1fr);
  gap: var(--pt-space-4);
  align-items: start;
}

.ecw-grid.has-side {
  grid-template-columns: clamp(400px, 30vw, 520px) minmax(340px, 1fr) clamp(280px, 22vw, 340px);
}

.ecw-col {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
}

.ecw-col-endpoints,
.ecw-col-cases,
.ecw-col-side {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel);
  background: var(--pt-panel);
  padding: var(--pt-space-3);
  max-height: calc(100vh - 250px);
  overflow: auto;
}

/* The left column keeps its header and batch toolbar in normal flow; only the card list scrolls. */
.ecw-col-endpoints {
  overflow: hidden;
}

.ecw-endpoints-list {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  min-height: 0;
  overflow-y: auto;
  padding-right: 2px;
}

.ecw-col-head {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-sm);
  color: var(--pt-muted);
  min-width: 0;
}

.ecw-col-head b {
  color: var(--pt-text);
}

.ecw-head-path {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}

.ecw-pick-all {
  margin-left: auto;
}

.ecw-side-title {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ecw-side-close {
  margin-left: auto;
  flex: none;
}

.ecw-side-scrim {
  display: none;
}

.ecw-none {
  color: var(--pt-faint);
  font-size: var(--pt-font-sm);
  padding: var(--pt-space-3) 0;
}

.ep-card {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  text-align: left;
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  cursor: pointer;
  font: inherit;
  color: var(--pt-text);
}

.ep-card:hover {
  border-color: var(--pt-line-hover);
  background: var(--pt-row-hover);
}

.ep-card.is-active {
  border-color: var(--pt-accent-line);
  box-shadow: inset 0 0 0 1px var(--pt-accent-soft);
  background: var(--pt-accent-soft);
}

.ep-card.is-wildcard {
  border-style: dashed;
}

.ep-card-top {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  min-width: 0;
}

.ep-pick {
  flex: none;
}

.ep-path {
  flex: 1 1 auto;
  min-width: 0;
  font-size: var(--pt-font-sm);
  font-weight: 600;
  line-height: 1.4;
  overflow-wrap: anywhere;
  word-break: break-word;
}

.ep-method {
  flex: none;
  display: inline-flex;
  align-items: center;
  height: 17px;
  padding: 0 5px;
  border: 1px solid var(--pt-line);
  border-radius: 4px;
  background: var(--pt-panel-2);
  font-family: var(--pt-mono);
  font-size: 10px;
  font-weight: 700;
  color: var(--pt-muted);
}

.ep-method-get,
.ep-method-head,
.ep-method-options {
  color: var(--pt-ok-text);
  border-color: var(--pt-ok-line);
  background: var(--pt-ok-soft);
}

.ep-method-post {
  color: var(--pt-accent-text);
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
}

.ep-method-put,
.ep-method-patch {
  color: var(--pt-warn-text);
  border-color: var(--pt-warn-line);
  background: var(--pt-warn-soft);
}

.ep-method-delete {
  color: var(--pt-p0-text);
  border-color: var(--pt-p0-line);
  background: var(--pt-p0-soft);
}

.ep-capsules {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
  min-width: 0;
}

.ep-issue {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.ep-issue-warning {
  color: var(--pt-warn-text);
}

.ep-issue-info {
  color: var(--pt-faint);
}

.ep-foot {
  font-size: 10.5px;
  color: var(--pt-faint);
}

.ep-group {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-2);
  padding-top: var(--pt-space-2);
  border-top: 1px dashed var(--pt-line);
}

.ep-group-head {
  display: flex;
  align-items: center;
  gap: var(--pt-space-1);
  font-size: var(--pt-font-xs);
  color: var(--pt-warn-text);
}

.ep-group-head small {
  flex: 1;
  min-width: 0;
  color: var(--pt-faint);
  font-size: 10.5px;
  line-height: 1.4;
}

.ecw-batch {
  flex: none;
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-accent-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-accent-soft);
  font-size: var(--pt-font-xs);
  line-height: 1.4;
  color: var(--pt-text);
}

.ecw-batch-count {
  color: var(--pt-muted);
}

.ecw-batch-count b {
  color: var(--pt-text);
}

.ecw-batch-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
}

.ecw-batch-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.ecw-issues {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 3px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
}

.ecw-issue-warning {
  color: var(--pt-warn-text);
}

.ecw-issue-info {
  color: var(--pt-faint);
}

.ecw-case-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-1);
  padding-top: var(--pt-space-2);
  border-top: 1px solid var(--pt-line-soft);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.ecw-case-head-main {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
  min-width: 0;
}

.ecw-case-pick-all {
  display: inline-flex;
  align-items: center;
}

.case-pick {
  flex: none;
}

.case-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  cursor: pointer;
}

.case-row:hover {
  background: var(--pt-row-hover);
}

.case-row.is-active {
  border-color: var(--pt-accent-line);
}

.case-row.is-off {
  opacity: 0.62;
}

.case-row-top {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.case-name {
  font-size: var(--pt-font-base);
  font-weight: 650;
  color: var(--pt-text);
}

.case-row-meta {
  margin-left: auto;
  font-size: 10.5px;
  color: var(--pt-faint);
}

.case-conds {
  display: flex;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
}

.case-cond {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 10.5px;
  color: var(--pt-muted);
}

.case-cond i {
  font-style: normal;
  color: var(--pt-faint);
}

.case-cond code {
  background: var(--pt-panel-2);
  border-radius: 4px;
  padding: 1px 5px;
}

.case-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 2px;
}

.dlg-op {
  width: 96px;
  flex: none;
}

.side-example-title {
  margin-top: 12px;
}

.side-example {
  margin: 6px 0 8px;
  padding: 8px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  background: var(--pt-surface-soft, rgba(125, 133, 152, 0.06));
  font-size: 11.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.ecw-example-note {
  color: var(--pt-warn-text, var(--pt-warning));
}

.ecw-trial-ok b {
  color: var(--pt-ok, #15803d);
}

.ecw-trial-miss b {
  color: var(--pt-warn-text, var(--pt-warning));
}

.side-block {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  padding: var(--pt-space-2) 0;
  border-top: 1px solid var(--pt-line-soft);
}

.side-block:first-of-type {
  border-top: 0;
  padding-top: 0;
}

.side-title {
  font-size: var(--pt-font-xs);
  font-weight: 700;
  letter-spacing: 0.02em;
  color: var(--pt-muted);
}

.side-text {
  margin: 0;
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
  color: var(--pt-text);
}

.side-text small {
  display: block;
  margin-top: 2px;
  color: var(--pt-faint);
  font-size: 10.5px;
  line-height: 1.45;
}

.side-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--pt-space-2);
}

/* The command is shown, not only copied: a person reading the panel should see what they would paste. */
.side-command {
  display: block;
  width: 100%;
  padding: var(--pt-space-2);
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel-2);
  color: inherit;
  font: inherit;
  text-align: left;
  cursor: pointer;
}

.side-command:hover {
  border-color: var(--pt-line-active);
  background: var(--pt-row-hover);
}

.side-command code {
  display: block;
  font-size: 11.5px;
  line-height: 1.5;
  color: var(--pt-text);
  word-break: break-all;
}

.side-command small {
  display: block;
  margin-top: 3px;
  color: var(--pt-faint);
  font-size: 10.5px;
}

.side-limits {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.side-usage {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
  padding-top: var(--pt-space-1);
  border-top: 1px dashed var(--pt-line-soft);
}

.side-usage-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-1);
  color: var(--pt-muted);
}

.usage-evidence {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--pt-space-1) var(--pt-space-2);
  border-radius: var(--pt-r-xs);
  background: var(--pt-panel-2);
  font-size: 10.5px;
  line-height: var(--pt-lh-xs);
}

.usage-evidence div {
  display: flex;
  gap: var(--pt-space-1);
  min-width: 0;
}

.usage-evidence dt {
  color: var(--pt-faint);
  flex: none;
  width: 52px;
}

.usage-evidence dd {
  margin: 0;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-text);
}

/* The claim verdict is a sentence about a switch that did not take, not a code value: it wraps, and it
   is the one row in this list allowed to look like a warning. */
.usage-evidence dd.is-warn {
  overflow: visible;
  white-space: normal;
  color: var(--pt-warn-text);
}

.usage-note {
  color: var(--pt-faint);
  font-size: 10.5px;
}

.case-hit {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--pt-space-1) var(--pt-space-2);
  font-size: 10.5px;
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.case-hit.is-quiet .case-hit-state {
  color: var(--pt-faint);
}

.case-hit-state {
  flex: none;
}

.case-hit-evidence {
  border: 0;
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  border-radius: var(--pt-r-xs);
  padding: 2px 6px;
  font-size: 10.5px;
  cursor: pointer;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.case-hit-evidence:hover {
  border-color: var(--pt-line-active);
}

/* A marker nobody claimed is not the same kind of fact as "3 次 · 最近 2 分钟": it means a switch did
   not take, so it gets its own line and the warning treatment instead of joining the grey evidence run. */
.case-hit-claim {
  flex: 1 0 100%;
  padding: 2px 6px;
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-xs);
  background: var(--pt-warn-soft);
  color: var(--pt-warn-text);
}

.case-hit-fault {
  padding: 2px 6px;
  border: 1px solid var(--pt-danger-pill-line, rgba(214, 69, 80, 0.4));
  border-radius: var(--pt-r-xs);
  background: var(--pt-danger-pill-bg, rgba(214, 69, 80, 0.07));
  color: var(--pt-danger);
}

.ecw-side-fault b {
  color: var(--pt-danger);
}

.ecw-traffic {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--pt-space-1) var(--pt-space-2);
  padding: var(--pt-space-1) var(--pt-space-2);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-xs);
  background: var(--pt-panel-2);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
}

.ecw-traffic-text {
  color: var(--pt-text);
}

.ecw-traffic-reasons {
  color: var(--pt-muted);
}

.ecw-traffic-claim {
  flex: 1 0 100%;
  color: var(--pt-warn-text);
}

.ecw-orphan {
  color: var(--pt-faint);
  cursor: help;
}

.ecw-stats .is-muted {
  color: var(--pt-faint);
}

.impact-order {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.impact-order li {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  padding: 3px var(--pt-space-2);
  border-radius: var(--pt-r-xs);
  background: var(--pt-panel-2);
  font-size: var(--pt-font-xs);
}

.impact-order li.is-self {
  background: var(--pt-accent-soft);
  box-shadow: inset 0 0 0 1px var(--pt-accent-line);
  font-weight: 650;
}

.impact-no {
  flex: none;
  width: 16px;
  color: var(--pt-faint);
  font-family: var(--pt-mono);
}

.impact-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-text);
}

.impact-pri {
  margin-left: auto;
  color: var(--pt-faint);
  font-size: 10.5px;
}

.dlg-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(240px, 300px);
  gap: var(--pt-space-4);
  align-items: start;
}

.dlg-form {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-3);
  min-width: 0;
}

.dlg-field {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
}

.dlg-field > label {
  font-size: var(--pt-font-xs);
  font-weight: 700;
  color: var(--pt-muted);
}

.dlg-inline {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

.dlg-inline-tail {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
}

/* 「响应方式」预设：紧凑的胶囊按钮，避免小弹窗里再塞一组卡片。 */
.dlg-fault-presets {
  display: flex;
  gap: var(--pt-space-1);
  flex-wrap: wrap;
}

.dlg-fault-preset {
  padding: 4px 10px;
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
  background: var(--pt-panel-2);
  border: 1px solid var(--pt-line-soft);
  border-radius: 999px;
  cursor: pointer;
  transition: border-color 0.15s ease, color 0.15s ease, background 0.15s ease;
}

.dlg-fault-preset:hover:not(:disabled) {
  border-color: var(--pt-line-hover);
  color: var(--pt-text);
}

.dlg-fault-preset.is-active {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-weight: 700;
}

.dlg-fault-preset:disabled {
  cursor: not-allowed;
  opacity: 0.6;
}

.dlg-fault-detail {
  margin-top: 2px;
}

.dlg-method {
  width: 108px;
  flex: none;
}

.dlg-ct {
  width: 168px;
}

.dlg-expiry {
  width: 132px;
}

.dlg-unit {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.dlg-body :deep(textarea) {
  font-family: var(--pt-mono);
  font-size: var(--pt-font-sm);
}

.dlg-preview {
  padding: 1px 6px;
  border: 1px solid var(--pt-accent-line);
  border-radius: var(--pt-r-xs);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-size: var(--pt-font-xs);
}

.dlg-modes {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: var(--pt-space-2);
}

.dlg-mode {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--pt-space-2);
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  text-align: left;
  cursor: pointer;
  font: inherit;
  color: var(--pt-text);
}

.dlg-mode:hover {
  border-color: var(--pt-line-hover);
}

.dlg-mode.is-on {
  border-color: var(--pt-accent-line);
  background: var(--pt-accent-soft);
}

.dlg-mode b {
  font-size: var(--pt-font-sm);
}

.dlg-mode span {
  font-size: 10.5px;
  line-height: 1.45;
  color: var(--pt-muted);
}

.dlg-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr) auto;
  gap: var(--pt-space-2);
  align-items: center;
}

.dlg-switch-line {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-sm);
  color: var(--pt-text);
}

.dlg-seq {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  padding: var(--pt-space-2);
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
}

.dlg-seq-step {
  display: grid;
  grid-template-columns: 20px 108px minmax(0, 1fr) auto;
  gap: var(--pt-space-2);
  align-items: center;
}

.dlg-seq-no {
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.dlg-limits {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 10.5px;
  line-height: 1.5;
  color: var(--pt-faint);
}

.dlg-adv {
  border-top: 1px solid var(--pt-line-soft);
}

.dlg-hint {
  font-size: 10.5px;
  line-height: 1.5;
  color: var(--pt-faint);
}

.dlg-err {
  font-size: var(--pt-font-xs);
  line-height: 1.5;
  color: var(--pt-p0-text);
}

.dlg-warn {
  font-size: var(--pt-font-xs);
  line-height: 1.5;
  color: var(--pt-warn-text);
}

.dlg-error {
  padding: var(--pt-space-2);
  border: 1px solid var(--pt-alert-danger-line);
  border-radius: var(--pt-r-xs);
  background: var(--pt-danger-pill-bg);
}

.dlg-check {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
  position: sticky;
  top: 0;
}

.dlg-marker {
  align-self: flex-start;
  padding: 2px 6px;
  border-radius: var(--pt-r-xs);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
  font-size: var(--pt-font-xs);
}

.dlg-problems {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-1);
}

.dlg-problem {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  padding: var(--pt-space-1) var(--pt-space-2);
  border-radius: var(--pt-r-xs);
}

.dlg-problem.is-err {
  color: var(--pt-p0-text);
  background: var(--pt-danger-pill-bg);
}

.dlg-problem.is-warn {
  color: var(--pt-warn-text);
  background: var(--pt-warn-soft);
}

.dlg-ok {
  color: var(--pt-ok-text);
}

.dlg-code {
  margin: 0;
  padding: var(--pt-space-2);
  border-radius: var(--pt-r-xs);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  font-family: var(--pt-mono);
  font-size: 11px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
}

.dlg-foot-hint {
  float: left;
  font-size: 10.5px;
  color: var(--pt-faint);
  line-height: 1.7;
}

@media (max-width: 1400px) {
  /* Below this the three columns cannot all keep a usable width, so the detail panel drops under the
     first two instead of forcing horizontal scrolling. */
  .ecw-grid.has-side {
    grid-template-columns: clamp(400px, 30vw, 520px) minmax(0, 1fr);
  }

  .ecw-col-side {
    grid-column: 1 / -1;
  }
}

@media (max-width: 1100px) {
  .ecw-grid,
  .ecw-grid.has-side {
    grid-template-columns: minmax(0, 1fr);
  }

  .ecw-col-endpoints,
  .ecw-col-cases,
  .ecw-col-side {
    max-height: none;
  }

  .ecw-endpoints-list {
    overflow-y: visible;
  }
}

@media (max-width: 980px) {
  /* Narrow screens: the Case detail becomes a drawer over the list instead of more stacked content. */
  .ecw-side-scrim {
    display: block;
    position: fixed;
    inset: 0;
    z-index: 1899;
    background: var(--pt-scrim);
  }

  .ecw-col-side {
    position: fixed;
    top: 0;
    right: 0;
    bottom: 0;
    left: auto;
    z-index: 1900;
    width: min(400px, 92vw);
    max-height: none;
    overflow: auto;
    border: 0;
    border-radius: 0;
    box-shadow: -18px 0 48px var(--pt-drawer-shadow);
  }

  .ecw-grid,
  .ecw-grid.has-side {
    grid-template-columns: minmax(0, 1fr);
  }

  .ecw-col-endpoints,
  .ecw-col-cases {
    max-height: none;
  }

  .dlg-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}
</style>
