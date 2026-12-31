<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import { useDeepLinkStore } from '../store/deepLink'
import { getLog, listLogs, exportLogs, replayLogs } from '../api/logs'
import { describeApiError } from '../api/client'
import { disableRule as apiDisableRule, enableRule, requestDisable } from '../api/collaboration'
import { backendBaseUrl } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'
import {
  exportLogParams,
  listLogParams,
  logFilterQuery,
  mergeLogFilterQuery,
  readLogFilters
} from '../utils/logQuery'
import { extractBatchNo, resolveLogPrefill } from '../utils/deepLink'
import { missReasonText } from '../utils/missReason'
import { buildCurlCommand, faultBadgeTitle, faultFromLog } from '../utils/faultLog'
import { describeReplayRow, replayActionLabel, summarizeReplayResults } from '../utils/logReplay'
import { confirmAction, promptAction } from '../utils/confirm'
import { useListSelection } from '../composables/useListSelection'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import PlatformJumpLinks from '../components/PlatformJumpLinks.vue'
import DeepLinkBanner from '../components/DeepLinkBanner.vue'
import TraceExplainDialog from '../components/TraceExplainDialog.vue'

const store = useProjectStore()
const deepLink = useDeepLinkStore()
// 请求级追踪解释（R28）：按追踪号还原命中规则 / 未命中原委
const traceVisible = ref(false)
const traceInitialId = ref('')
const route = useRoute()
const router = useRouter()
const project = computed(() => store.currentProject)

const logs = ref([])
const total = ref(0)
const page = ref(1)
const size = ref(20)
const logTypes = ['HTTP', 'METHOD', 'MQ', 'CACHE']
const initialUrlFilters = readLogFilters(route.query)
const initialPrefill = resolveLogPrefill(route.query, deepLink.$state)
const type = ref(initialUrlFilters.type)
const matched = ref(initialUrlFilters.matched)
const traceFilter = ref(initialPrefill.traceId)
const tradeBatchFilter = ref(initialPrefill.tradeBatch)
const headerNameFilter = ref(initialUrlFilters.headerName)
const headerValueFilter = ref(initialUrlFilters.headerValue)
const instanceFilter = ref(initialUrlFilters.instanceId)
const pathFilter = ref(initialUrlFilters.path)
const ruleFilter = ref(initialUrlFilters.ruleId)
const faultFilter = ref(Boolean(initialUrlFilters.fault))
const ruleIdParam = computed(() => {
  const value = String(ruleFilter.value || '').trim()
  return /^\d+$/.test(value) ? Number(value) : undefined
})
const ruleFilterInvalid = computed(() =>
  Boolean(String(ruleFilter.value || '').trim()) && !ruleIdParam.value
)

function parseRuleId(value) {
  const text = String(value || '').trim()
  return /^\d+$/.test(text) ? Number(text) : undefined
}

function appliedLogFilters() {
  const applied = effectiveRouteFilters(route.query)
  return {
    type: applied.type,
    matched: applied.matched,
    environment: store.currentEnvironmentCode,
    traceId: applied.traceId,
    tradeBatch: applied.tradeBatch,
    headerName: applied.headerName,
    headerValue: applied.headerValue,
    instanceId: applied.instanceId,
    ruleId: parseRuleId(applied.ruleId),
    path: applied.path,
    fault: applied.fault === true
  }
}
const loading = ref(false)
const exporting = ref(false)
const loadError = ref('')
const detail = ref(null)
const actionLoading = ref(false)
let loadedDetailId = null

const selection = useListSelection({
  items: logs,
  getId: (row) => row.id,
  param: 'id',
  fallback: false,
  onSelect: (row) => loadDetail(row),
  onClear: () => {
    detail.value = null
    loadedDetailId = null
  }
})

// The top switcher is the single environment scope for logs as well.
watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id]) => {
    logs.value = []
    total.value = 0
    page.value = 1
    detail.value = null
    loadedDetailId = null
    if (!id) return
    await load()
  },
  { immediate: true }
)

const FILTER_DEBOUNCE_MS = 300
let filterTimer = null
let lastRouteFilterKey = ''

function collectFilters() {
  return {
    type: type.value,
    matched: matched.value,
    traceId: traceFilter.value,
    tradeBatch: tradeBatchFilter.value,
    headerName: headerNameFilter.value,
    headerValue: headerValueFilter.value,
    instanceId: instanceFilter.value,
    path: pathFilter.value,
    ruleId: ruleFilter.value,
    fault: faultFilter.value
  }
}

function effectiveRouteFilters(query) {
  const url = readLogFilters(query)
  const prefill = resolveLogPrefill(query, deepLink.$state)
  return {
    ...url,
    traceId: prefill.traceId,
    tradeBatch: prefill.tradeBatch
  }
}

function filtersSignature(filters) {
  return JSON.stringify(logFilterQuery(filters))
}

function routeFilterSignature() {
  return filtersSignature(effectiveRouteFilters(route.query))
}

function applyRouteFiltersToInputs() {
  const effective = effectiveRouteFilters(route.query)
  type.value = effective.type
  matched.value = effective.matched
  traceFilter.value = effective.traceId
  tradeBatchFilter.value = effective.tradeBatch
  headerNameFilter.value = effective.headerName
  headerValueFilter.value = effective.headerValue
  instanceFilter.value = effective.instanceId
  pathFilter.value = effective.path
  ruleFilter.value = effective.ruleId
  faultFilter.value = effective.fault === true
}

function querySignature(query) {
  const keys = Object.keys(query || {}).sort()
  return JSON.stringify(keys.map((key) => [key, query[key]]))
}

function clearFilterTimer() {
  if (filterTimer) {
    clearTimeout(filterTimer)
    filterTimer = null
  }
}

// Pagination, refresh and export read the filters already active in the URL, never pending input.
function handleSizeChange() {
  page.value = 1
  load()
}

lastRouteFilterKey = routeFilterSignature()

// Address bar is the source of truth: refresh, shared links and back/forward all land here.
watch(
  routeFilterSignature,
  (nextKey) => {
    if (nextKey === lastRouteFilterKey) return
    lastRouteFilterKey = nextKey
    applyRouteFiltersToInputs()
    if (ruleFilterInvalid.value) {
      ElMessage.warning('规则 ID 需为数字')
      return
    }
    page.value = 1
    load()
  }
)

// Direct interaction: typing applies automatically after a short debounce, Enter/查询 applies now.
watch(
  () => filtersSignature(collectFilters()),
  (key) => {
    if (key === lastRouteFilterKey) return
    clearFilterTimer()
    filterTimer = setTimeout(() => {
      filterTimer = null
      if (filtersSignature(collectFilters()) === lastRouteFilterKey) return
      applyFiltersNow()
    }, FILTER_DEBOUNCE_MS)
  }
)

onBeforeUnmount(clearFilterTimer)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listLogs(store.currentId, listLogParams({
      ...appliedLogFilters(),
      page: page.value - 1,
      size: size.value
    }))
    logs.value = data.content
    total.value = data.totalElements
  } catch (error) {
    loadError.value = describeApiError(error, '调用日志加载失败')
  } finally {
    loading.value = false
  }
}

async function applyFiltersNow(options = {}) {
  clearFilterTimer()
  if (ruleFilterInvalid.value) {
    ElMessage.warning('规则 ID 需为数字')
    return
  }
  const collected = collectFilters()
  if (deepLink.hasContext && !String(collected.traceId || '').trim() && !String(collected.tradeBatch || '').trim()) {
    deepLink.clear()
  }
  const nextQuery = mergeLogFilterQuery(route.query, collected)
  for (const key of options.deleteKeys || []) delete nextQuery[key]
  const nextKey = filtersSignature(effectiveRouteFilters(nextQuery))
  if (querySignature(route.query) === querySignature(nextQuery)) {
    lastRouteFilterKey = nextKey
    page.value = 1
    await load()
    return
  }
  const filtersChanged = nextKey !== lastRouteFilterKey
  await router.push({ path: route.path, query: nextQuery, hash: route.hash })
  if (!filtersChanged) {
    page.value = 1
    await load()
  }
}

async function clearFilters() {
  deepLink.clear()
  type.value = ''
  matched.value = ''
  traceFilter.value = ''
  tradeBatchFilter.value = ''
  headerNameFilter.value = ''
  headerValueFilter.value = ''
  instanceFilter.value = ''
  pathFilter.value = ''
  ruleFilter.value = ''
  faultFilter.value = false
  await applyFiltersNow({ deleteKeys: ['runId'] })
}

async function copyFilterLink() {
  const query = mergeLogFilterQuery(route.query, collectFilters())
  const href = router.resolve({ path: route.path, query, hash: route.hash }).href
  const url = `${window.location.origin}${href}`
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success('筛选链接已复制，刷新或分享可恢复当前条件')
  } catch (error) {
    ElMessage.info(url)
  }
}

function downloadFilename(headers) {
  const disposition = headers?.['content-disposition'] || ''
  const utf8 = disposition.match(/filename\*=UTF-8''([^;]+)/i)
  if (utf8?.[1]) {
    try {
      return decodeURIComponent(utf8[1])
    } catch (error) {
      return utf8[1]
    }
  }
  const plain = disposition.match(/filename="?([^";]+)"?/i)
  return plain?.[1] || `invocation-logs-${project.value?.code || 'project'}.csv`
}

async function exportCsv() {
  if (!store.currentId) return
  exporting.value = true
  try {
    const response = await exportLogs(store.currentId, exportLogParams(appliedLogFilters()))
    const blob = response.data instanceof Blob
      ? response.data
      : new Blob([response.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = downloadFilename(response.headers)
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    const count = Number(response.headers?.['x-export-count'] ?? 0)
    const truncated = response.headers?.['x-export-truncated'] === 'true'
    if (truncated) {
      ElMessage.warning(`已导出最近 ${count} 条（超过上限，较早日志未包含）`)
    } else {
      ElMessage.success(`已导出 ${count} 条调用日志`)
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '导出日志失败'))
  } finally {
    exporting.value = false
  }
}

function openDetail(row) {
  if (!row) return
  selection.select(row)
}

async function loadDetail(row) {
  detail.value = row
  if (!row || loadedDetailId === row.id) return
  loadedDetailId = row.id
  try {
    const { data } = await getLog(store.currentId, row.id)
    if (detail.value?.id === row.id) {
      detail.value = data
    }
  } catch (error) {
    ElMessage.warning('日志详情加载失败，已显示列表中的摘要')
  }
}

function closeDetail() {
  selection.clear()
}

function openTraceDialog() {
  traceInitialId.value = String(traceFilter.value || detail.value?.traceId || '').trim()
  traceVisible.value = true
}

function filterByTrace(traceId) {
  traceFilter.value = traceId
  applyFiltersNow()
}

async function clearDeepLinkContext() {
  deepLink.clear()
  traceFilter.value = ''
  tradeBatchFilter.value = ''
  await applyFiltersNow({ deleteKeys: ['runId'] })
}

const detailBatchNo = computed(() => extractBatchNo({
  tradeBatch: detail.value?.tradeBatch,
  headerText: detail.value?.requestHeaders,
  body: detail.value?.requestBody || detail.value?.responseSummary
}))

function filterByHeader(name, value) {
  headerNameFilter.value = name || ''
  headerValueFilter.value = value || ''
  applyFiltersNow()
}

/**
 * The backend stores request headers as sanitized "Name: value" lines. The detail page renders
 * them as a two-column table instead of one text blob, keeping the raw line when it has no colon.
 */
const requestHeaderEntries = computed(() => {
  const lines = (detail.value?.requestHeaders || '').split('\n').filter(Boolean)
  return lines.map((line, index) => {
    const separator = line.indexOf(':')
    const name = separator < 0 ? '' : line.slice(0, separator).trim()
    const value = separator < 0 ? line : line.slice(separator + 1).trim()
    return { key: `${index}-${name}`, name, value }
  })
})

function pad(value) {
  return String(value).padStart(2, '0')
}

function formatTime(value) {
  if (!value) return '-'
  const date = new Date(value)
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())} `
    + `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function shortTrace(value) {
  if (!value) return ''
  return value.length > 14 ? `${value.slice(0, 14)}…` : value
}

function typeBadgeClass(typeValue) {
  return {
    HTTP: 'pt-badge--accent',
    METHOD: 'pt-badge--purple',
    MQ: 'pt-badge--info',
    CACHE: 'pt-badge--p2'
  }[typeValue] || 'pt-badge--neutral'
}

function rowClass({ row }) {
  return row.matched ? '' : 'row-miss'
}

const DIFF_LINE_LIMIT = 320

function diffText(value) {
  if (!value) return ''
  try {
    return JSON.stringify(JSON.parse(value), null, 2)
  } catch (error) {
    return String(value)
  }
}

function buildLineDiff(leftText, rightText) {
  const leftLines = leftText ? leftText.split('\n') : []
  const rightLines = rightText ? rightText.split('\n') : []
  const truncated = leftLines.length > DIFF_LINE_LIMIT || rightLines.length > DIFF_LINE_LIMIT
  const left = leftLines.slice(0, DIFF_LINE_LIMIT)
  const right = rightLines.slice(0, DIFF_LINE_LIMIT)
  const n = left.length
  const m = right.length
  const matrix = Array.from({ length: n + 1 }, () => new Int32Array(m + 1))
  for (let i = n - 1; i >= 0; i -= 1) {
    for (let j = m - 1; j >= 0; j -= 1) {
      matrix[i][j] = left[i] === right[j]
        ? matrix[i + 1][j + 1] + 1
        : Math.max(matrix[i + 1][j], matrix[i][j + 1])
    }
  }
  const rows = []
  let added = 0
  let removed = 0
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (left[i] === right[j]) {
      rows.push({ leftNo: i + 1, left: left[i], rightNo: j + 1, right: right[j], type: 'same' })
      i += 1
      j += 1
    } else if (matrix[i + 1][j] >= matrix[i][j + 1]) {
      rows.push({ leftNo: i + 1, left: left[i], rightNo: '', right: '', type: 'removed' })
      removed += 1
      i += 1
    } else {
      rows.push({ leftNo: '', left: '', rightNo: j + 1, right: right[j], type: 'added' })
      added += 1
      j += 1
    }
  }
  while (i < n) {
    rows.push({ leftNo: i + 1, left: left[i], rightNo: '', right: '', type: 'removed' })
    removed += 1
    i += 1
  }
  while (j < m) {
    rows.push({ leftNo: '', left: '', rightNo: j + 1, right: right[j], type: 'added' })
    added += 1
    j += 1
  }
  return { rows, added, removed, truncated }
}

const bodyDiff = computed(() =>
  buildLineDiff(diffText(detail.value?.requestBody), diffText(detail.value?.responseSummary))
)

const diagnostics = computed(() => {
  if (!detail.value?.diagnostics) return null
  try {
    return JSON.parse(detail.value.diagnostics)
  } catch (error) {
    return null
  }
})

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/${section}`
}

const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

const origin = computed(() => route.fullPath)

const httpMockUrl = computed(() => {
  if (!detail.value || detail.value.type !== 'HTTP' || !project.value) return ''
  const path = detail.value.requestPath || detail.value.target || '/'
  const query = detail.value.requestQuery ? `?${detail.value.requestQuery}` : ''
  return `${backendBaseUrl}/mock/${project.value.code}${path}${query}`
})

function curlCommand() {
  if (!httpMockUrl.value) return ''
  return buildCurlCommand({
    method: detail.value.httpMethod || 'GET',
    url: httpMockUrl.value,
    headersText: detail.value.requestHeaders || '',
    body: detail.value.requestBody || ''
  })
}

/** 故障注入记录在列表 / 详情里显示中文徽标，而不是裸的 000。 */
function rowFault(row) {
  return faultFromLog(row)
}

const detailFault = computed(() => faultFromLog(detail.value))
const detailFaultTitle = computed(() => faultBadgeTitle(detailFault.value))

async function copyCurl() {
  const command = curlCommand()
  if (!command) return
  try {
    await navigator.clipboard.writeText(command)
    ElMessage.success('curl 已复制（敏感请求头已脱敏为 ***）')
  } catch (error) {
    ElMessage.warning('复制失败，请手动选择命令')
  }
}

function replay() {
  if (!detail.value) return
  const log = detail.value
  router.push({
    path: sectionPath('debug'),
    query: {
      method: log.httpMethod || '',
      path: log.requestPath || '',
      query: log.requestQuery || '',
      headers: log.requestHeaders || '',
      body: log.requestBody || '',
      autoSend: '1',
      traceId: log.traceId || '',
      returnTo: origin.value
    }
  })
}

// —— 一键重放（R4）：HTTP 走真实链路、MQ 重新发布、方法按当前规则推演 ——
const replayVisible = ref(false)
const replayLoading = ref(false)
const replayRows = ref([])
const replayScope = ref('')
const batchMode = ref(false)
const batchIds = ref(new Set())
const batchCount = computed(() => batchIds.value.size)

function toggleBatchMode() {
  batchMode.value = !batchMode.value
  if (!batchMode.value) batchIds.value = new Set()
}

function toggleBatchId(row) {
  const key = String(row.id)
  const next = new Set(batchIds.value)
  if (next.has(key)) {
    next.delete(key)
  } else {
    if (next.size >= 50) {
      ElMessage.warning('单次最多重放 50 条，先取消一部分再选')
      return
    }
    next.add(key)
  }
  batchIds.value = next
}

function isBatchChecked(row) {
  return batchIds.value.has(String(row.id))
}

const replayPrepared = computed(() =>
  replayRows.value.map((row) => ({ raw: row, view: describeReplayRow(row) }))
)

async function runReplay(logIds, scopeLabel) {
  if (!store.currentId || !logIds.length) return
  replayScope.value = scopeLabel
  replayVisible.value = true
  replayLoading.value = true
  replayRows.value = []
  try {
    const { data } = await replayLogs(store.currentId, logIds)
    replayRows.value = data.results || []
    const stats = summarizeReplayResults(replayRows.value)
    if (stats.replayed) {
      ElMessage.success(`重放完成：${stats.replayed} 条已执行，${stats.refused} 条给出原因`)
    } else {
      ElMessage.info(`本批 ${stats.total} 条都不可重放，原因和下一步见弹窗`)
    }
    // 实时重放会新增调用日志，让列表与证据链保持同步。
    await load()
  } catch (error) {
    replayVisible.value = false
    ElMessage.error(describeApiError(error, '重放失败'))
  } finally {
    replayLoading.value = false
  }
}

function replayDetail() {
  if (!detail.value) return
  runReplay([detail.value.id], `${detail.value.type} · ${detail.value.target || '#' + detail.value.id}`)
}

function replaySelected() {
  if (!batchCount.value) return
  runReplay([...batchIds.value].map(Number), `批量 ${batchCount.value} 条`)
  batchMode.value = false
  batchIds.value = new Set()
}

/** 跳转到本次重放留下的新日志（按 traceId 过滤当前列表）。 */
function viewReplayTrace(view) {
  replayVisible.value = false
  if (view.traceId) filterByTrace(view.traceId)
}

function viewReplayTopic(view) {
  if (!view.topicId) return
  router.push({
    path: sectionPath('mq'),
    query: { topicId: String(view.topicId), msg: '1', returnTo: origin.value }
  })
}

const REPLAY_BADGE_TONES = { success: 'ok', warning: 'warn', danger: 'danger', info: 'neutral' }

function replayBadgeTone(tone) {
  return REPLAY_BADGE_TONES[tone] || 'neutral'
}

function editRule() {
  if (!detail.value) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: detail.value.ruleId, returnTo: origin.value }
  })
}

function editRuleFromRow(row) {
  if (!row?.ruleId) return
  const section = row.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: row.ruleId, returnTo: origin.value }
  })
}

function editCandidate(candidate) {
  if (!detail.value || !candidate?.ruleId) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  router.push({
    path: sectionPath(section),
    query: { editRuleId: candidate.ruleId, returnTo: origin.value }
  })
}

function saveAsRule() {
  if (!detail.value) return
  const section = detail.value.type === 'METHOD' ? 'method-rules' : 'http-rules'
  if (!['HTTP', 'METHOD'].includes(detail.value.type)) {
    ElMessage.warning('只有 HTTP / 方法调用可以存为 Mock 规则')
    return
  }
  router.push({
    path: sectionPath(section),
    query: { fromLogId: detail.value.id, returnTo: origin.value }
  })
}

function debugSame() {
  router.push({
    path: sectionPath('debug'),
    query: {
      method: detail.value?.httpMethod || '',
      path: detail.value?.requestPath || '',
      query: detail.value?.requestQuery || '',
      autoSend: '1',
      returnTo: origin.value
    }
  })
}

function onRowCommand(command, row) {
  detail.value = row
  if (command === 'replay') replay()
  else if (command === 'save') saveAsRule()
  else if (command === 'curl') copyCurl()
}

async function disableRule() {
  if (!detail.value?.ruleId) return
  const log = detail.value
  if (!(await confirmAction(
    log.type === 'HTTP'
      ? `停用「${log.ruleName || '#' + log.ruleId}」？HTTP 规则停用后该请求返回 404 NO_RULE，不会回落真实接口。`
      : log.type === 'METHOD'
        ? `停用「${log.ruleName || '#' + log.ruleId}」？方法规则停用后将调用真实方法。`
        : `停用「${log.ruleName || '#' + log.ruleId}」？停用后消息消费不再应用该规则。`,
    '停用规则',
    { type: 'warning' }
  ))) return
  actionLoading.value = true
  try {
    await apiDisableRule(
      store.currentId,
      log.type,
      log.ruleId,
      '从调用日志停用',
      { skipGlobalError: true }
    )
    ElMessage.success(`已停用规则「${log.ruleName || '#' + log.ruleId}」`)
    if (detail.value?.id === log.id) {
      detail.value = { ...detail.value, ruleOwner: detail.value.ruleOwner }
    }
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '停用规则失败'))
  } finally {
    actionLoading.value = false
  }
}

async function enableOneHour() {
  if (!detail.value?.ruleId) return
  const log = detail.value
  actionLoading.value = true
  try {
    await enableRule(
      store.currentId,
      log.type,
      log.ruleId,
      { minutes: 60 },
      { skipGlobalError: true }
    )
    ElMessage.success(`已开启 1 小时：「${log.ruleName || '#' + log.ruleId}」`)
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '开启规则失败'))
  } finally {
    actionLoading.value = false
  }
}

async function applyDisable() {
  if (!detail.value?.ruleId || actionLoading.value) return
  const log = detail.value
  const value = await promptAction(
    `向规则 owner「${actorLabel(log.ruleOwner)}」申请停用「${log.ruleName || '#' + log.ruleId}」，请填写原因：`,
    '申请停用',
    { inputPattern: /\S+/, inputErrorMessage: '请填写申请原因', confirmButtonText: '提交申请' }
  )
  if (value === null) return
  actionLoading.value = true
  try {
    await requestDisable(
      store.currentId,
      log.type,
      log.ruleId,
      value,
      { skipGlobalError: true }
    )
    ElMessage.success('停用申请已记录到活动流')
  } catch (error) {
    ElMessage.error(describeApiError(error, '申请停用失败'))
  } finally {
    actionLoading.value = false
  }
}
</script>

<template>
  <div class="page">
    <PageHeader title="调用日志" :subtitle="`HTTP / 方法 / 消息 / 缓存命中记录 · 当前环境 ${store.currentEnvironment ? store.currentEnvironment.name + ' (' + store.currentEnvironment.code + ')' : '默认环境'}`">
      <template #actions>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
        <el-button data-testid="logs-trace-explain" @click="openTraceDialog">追踪解释</el-button>
        <el-button :loading="exporting" @click="exportCsv">导出 CSV</el-button>
        <el-button @click="load">刷新</el-button>
      </template>
    </PageHeader>

    <DeepLinkBanner hint="已带入调用日志筛选" @clear="clearDeepLinkContext" />

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="调用日志归属项目并按环境过滤，先创建或加入一个项目。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div
      v-else
      class="md-layout"
      :class="{ 'has-selection': Boolean(detail) }"
      @keydown="selection.onKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>调用记录</span>
            <small>{{ total }} 条</small>
          </div>
          <div class="log-filter-row">
            <el-select v-model="type" placeholder="全部类型" clearable size="small" class="log-filter-select" @change="applyFiltersNow">
              <el-option label="HTTP" value="HTTP" />
              <el-option label="METHOD" value="METHOD" />
              <el-option label="MQ" value="MQ" />
              <el-option label="CACHE" value="CACHE" />
            </el-select>
            <el-select v-model="matched" placeholder="命中情况" clearable size="small" class="log-filter-select" @change="applyFiltersNow">
              <el-option label="仅命中" value="true" />
              <el-option label="仅未命中" value="false" />
            </el-select>
            <el-checkbox
              v-model="faultFilter"
              size="small"
              class="log-fault-filter"
              @change="applyFiltersNow"
            >只看故障注入</el-checkbox>
          </div>
          <el-input
            v-model="traceFilter"
            placeholder="按 Trace ID 定位"
            clearable
            size="small"
            class="md-list-search"
            @keyup.enter="applyFiltersNow"
            @clear="applyFiltersNow"
          />
          <el-input
            v-model="tradeBatchFilter"
            placeholder="按批次号（X-Trade-Batch）"
            clearable
            size="small"
            class="md-list-search log-batch-filter"
            @keyup.enter="applyFiltersNow"
            @clear="applyFiltersNow"
          />
          <el-input
            v-model="instanceFilter"
            placeholder="按实例筛选"
            clearable
            size="small"
            class="md-list-search log-instance-filter"
            @keyup.enter="applyFiltersNow"
            @clear="applyFiltersNow"
          />
          <div class="log-filter-row log-header-filter">
            <el-input
              v-model="headerNameFilter"
              placeholder="请求头名（可选）"
              clearable
              size="small"
              class="log-filter-select"
              @keyup.enter="applyFiltersNow"
              @clear="applyFiltersNow"
            />
            <el-input
              v-model="headerValueFilter"
              placeholder="请求头值"
              clearable
              size="small"
              class="log-filter-select"
              @keyup.enter="applyFiltersNow"
              @clear="applyFiltersNow"
            />
          </div>
          <div class="log-filter-row">
            <el-input
              v-model="pathFilter"
              placeholder="按路径关键字"
              clearable
              size="small"
              class="log-filter-select"
              @keyup.enter="applyFiltersNow"
              @clear="applyFiltersNow"
            />
            <el-input
              v-model="ruleFilter"
              placeholder="按规则 ID"
              clearable
              size="small"
              class="log-filter-select"
              @keyup.enter="applyFiltersNow"
              @clear="applyFiltersNow"
            />
          </div>
          <p v-if="ruleFilterInvalid" class="log-filter-error">规则 ID 需为数字</p>
          <div class="log-filter-actions">
            <el-button size="small" plain :type="(!logs.length || detail) ? 'default' : 'primary'" @click="applyFiltersNow">查询</el-button>
            <el-button size="small" @click="clearFilters">清空筛选</el-button>
            <el-button size="small" text @click="copyFilterLink">复制筛选链接</el-button>
          </div>
          <div class="log-replay-bar">
            <el-button
              size="small"
              :type="batchMode ? 'primary' : 'default'"
              plain
              :disabled="!logs.length"
              @click="toggleBatchMode"
            >
              {{ batchMode ? '退出批量重放' : '批量重放' }}
            </el-button>
            <template v-if="batchMode">
              <span class="log-replay-count">已选 {{ batchCount }} / 50</span>
              <el-button
                size="small"
                type="primary"
                :disabled="!batchCount"
                :loading="replayLoading"
                @click="replaySelected"
              >
                重放选中 {{ batchCount }} 条
              </el-button>
            </template>
          </div>
          <p v-if="batchMode" class="log-filter-hint">
            勾选后一键重放：HTTP 走真实链路并新增日志，MQ 向原主题重新发布，方法记录按当前规则推演（不产生日志）；不可重放的会给出原因和下一步。
          </p>
          <p class="log-filter-hint">输入后约 0.3 秒自动筛选，回车立即生效；条件已同步到地址栏，刷新可恢复。</p>
        </div>

        <div class="md-list-scroll">
          <ErrorState v-if="loadError" title="调用日志加载失败" :message="loadError" @retry="load" />
          <LoadingSkeleton v-else-if="loading && !logs.length" :rows="6" />
          <EmptyState
            v-else-if="!logs.length"
            plain
            title="没有调用日志"
            description="发起一次 Mock 调用，或清空筛选条件后重试。"
            icon="file"
          >
            <template #actions>
              <el-button size="small" type="primary" @click="router.push(sectionPath('debug'))">前往调试台</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <div
              v-for="row in logs"
              :key="row.id"
              class="md-item"
              :class="{ 'is-active': String(selection.selectedId.value) === String(row.id) }"
              role="button"
              tabindex="0"
              @click="batchMode ? toggleBatchId(row) : openDetail(row)"
              @keydown.enter.prevent="batchMode ? toggleBatchId(row) : openDetail(row)"
            >
              <el-checkbox
                v-if="batchMode"
                class="log-replay-check"
                :model-value="isBatchChecked(row)"
                @click.stop
                @keydown.stop
                @change="toggleBatchId(row)"
              />
              <span class="log-type-dot" :class="`is-${row.type.toLowerCase()}`" aria-hidden="true" />
              <span class="md-item-main">
                <span class="md-item-title">
                  <span class="mono">{{ row.target || '-' }}</span>
                </span>
                <span class="md-item-meta">
                  <button
                    v-if="row.ruleId && ['HTTP', 'METHOD'].includes(row.type)"
                    type="button"
                    class="log-rule-link"
                    :title="`查看规则 #${row.ruleId}`"
                    @click.stop="editRuleFromRow(row)"
                    @keydown.stop
                  >
                    <span class="mono">#{{ row.ruleId }}</span>
                    <span v-if="row.ruleName">{{ row.ruleName }}</span>
                  </button>
                  <span v-else>{{ row.ruleName || (row.ruleId ? `#${row.ruleId}` : '未关联规则') }}</span>
                  <span>·</span>
                  <span>{{ formatTime(row.createdAt) }}</span>
                </span>
                <span class="md-item-meta">
                  <span class="mono">{{ row.durationMs }} ms</span>
                  <span
                    v-if="row.missReason"
                    class="log-miss-reason"
                    :title="missReasonText(row.missReason)"
                  >· {{ missReasonText(row.missReason) }}</span>
                </span>
              </span>
              <span class="md-item-flags">
                <StatusTag :status="row.matched ? 'success' : 'danger'" :label="row.matched ? '命中' : '未命中'" />
                <PtBadge v-if="rowFault(row)" tone="danger" :title="`${rowFault(row).kind}：响应体未返回`">
                  故障 · {{ rowFault(row).label }}
                </PtBadge>
              </span>
              <span class="log-open" aria-hidden="true"><PtIcon name="chev" :size="12" /></span>
            </div>
          </template>
        </div>

        <div class="md-list-foot">
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="size"
            :total="total"
            :page-sizes="[10, 20, 50, 100]"
            small
            layout="sizes, prev, pager, next"
            @current-change="load"
            @size-change="handleSizeChange"
          />
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="closeDetail" />

      <section v-if="detail" class="md-detail-panel">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeDetail">
          <PtIcon name="x" :size="16" />
        </button>

        <header class="md-detail-head">
          <div class="md-detail-title">
            <div class="md-tag-row">
              <span class="pt-badge" :class="typeBadgeClass(detail.type)">{{ detail.type }}</span>
              <StatusTag :status="detail.matched ? 'success' : 'danger'" :label="detail.matched ? '命中规则' : '未命中'" />
              <PtBadge v-if="detailFault" tone="danger" :title="detailFaultTitle">故障 · {{ detailFault.label }}</PtBadge>
              <span class="md-kbd-hint">#{{ detail.id }}</span>
            </div>
            <h2 class="log-detail-title mono">{{ detail.target || '-' }}</h2>
            <p>
              {{ formatTime(detail.createdAt) }} · {{ detail.durationMs }} ms
              <template v-if="detail.instanceId"> · {{ detail.instanceId }}</template>
            </p>
          </div>
        </header>

        <div class="md-detail-actions log-detail-actions">
          <el-button size="small" type="primary" plain :loading="replayLoading" @click="replayDetail">
            {{ replayActionLabel(detail.type, detail.target) }}
          </el-button>
          <el-button v-if="detail.type === 'HTTP'" size="small" @click="replay">改参重放（调试台）</el-button>
          <el-button v-if="detail.type === 'HTTP'" size="small" @click="copyCurl">复制 curl</el-button>
          <el-button
            v-if="detail.type === 'HTTP' || detail.type === 'METHOD'"
            size="small"
            type="primary"
            plain
            @click="saveAsRule"
          >存为规则</el-button>
          <el-button v-if="detail.ruleId" size="small" @click="editRule">查看规则</el-button>
          <el-button v-if="detail.ruleId" size="small" type="danger" plain :loading="actionLoading" @click="disableRule">
            停用规则
          </el-button>
          <el-button v-if="detail.ruleId" size="small" plain :loading="actionLoading" @click="enableOneHour">
            开启 1 小时
          </el-button>
          <el-button v-if="detail.ruleId" size="small" plain :loading="actionLoading" @click="applyDisable">申请停用</el-button>
          <el-button v-if="detail.type === 'HTTP'" size="small" plain @click="debugSame">去调试面板</el-button>
          <PlatformJumpLinks :batch="detailBatchNo" :trace-id="detail.traceId || ''" />
        </div>

        <div class="md-detail-body log-detail-body">
          <section class="detail-section">
            <div class="pt-sec-head">
              <h2>调用上下文</h2>
              <span class="cnt">日志 #{{ detail.id }}</span>
            </div>
            <dl class="detail-grid">
              <div class="detail-field">
                <dt>Trace ID</dt>
                <dd>
                  <el-button v-if="detail.traceId" link type="primary" class="mono" @click="filterByTrace(detail.traceId)">
                    {{ detail.traceId }}
                  </el-button>
                  <span v-else>-</span>
                </dd>
              </div>
              <div class="detail-field">
                <dt>客户端 Trace ID（X-Trace-Id）</dt>
                <dd>
                  <el-button
                    v-if="detail.clientTraceId"
                    link
                    type="primary"
                    class="mono"
                    @click="filterByTrace(detail.clientTraceId)"
                  >
                    {{ detail.clientTraceId }}
                  </el-button>
                  <span v-else class="muted">-</span>
                </dd>
              </div>
              <div class="detail-field">
                <dt>批次号（X-Trade-Batch）</dt>
                <dd>
                  <span v-if="detailBatchNo" class="mono">{{ detailBatchNo }}</span>
                  <span v-else class="muted">-</span>
                </dd>
              </div>
              <div class="detail-field">
                <dt>环境</dt>
                <dd>{{ detail.environment || '项目级' }}</dd>
              </div>
              <div class="detail-field">
                <dt>实例</dt>
                <dd>
                  <span v-if="detail.instanceId" class="mono">{{ detail.instanceId }}</span>
                  <span v-else class="muted">-</span>
                </dd>
              </div>
              <div class="detail-field">
                <dt>来源 IP（TCP）</dt>
                <dd>
                  <span v-if="detail.remoteIp" class="mono">{{ detail.remoteIp }}</span>
                  <span v-else class="muted">-</span>
                </dd>
              </div>
              <div class="detail-field wide">
                <dt>方法 / 路径</dt>
                <dd class="mono">{{ detail.httpMethod || '-' }} {{ detail.requestPath || detail.target || '-' }}</dd>
              </div>
              <div class="detail-field">
                <dt>时间</dt>
                <dd class="mono">{{ formatTime(detail.createdAt) }}</dd>
              </div>
              <div class="detail-field">
                <dt>耗时</dt>
                <dd class="mono">{{ detail.durationMs }} ms</dd>
              </div>
            </dl>
          </section>

          <section class="detail-section">
            <div class="pt-sec-head"><h2>命中与规则</h2></div>
            <dl class="detail-grid">
              <div class="detail-field">
                <dt>命中结果</dt>
                <dd>
                  <StatusTag :status="detail.matched ? 'success' : 'danger'" :label="detail.matched ? '命中规则' : '未命中'" />
                </dd>
              </div>
              <div class="detail-field">
                <dt>未命中原因</dt>
                <dd>{{ missReasonText(detail.missReason) || '-' }}</dd>
              </div>
              <div class="detail-field">
                <dt>规则</dt>
                <dd>
                  <template v-if="detail.ruleId">
                    <button
                      v-if="['HTTP', 'METHOD'].includes(detail.type)"
                      type="button"
                      class="log-rule-link"
                      :title="`查看规则 #${detail.ruleId}`"
                      @click="editRule"
                    >
                      <span class="mono">#{{ detail.ruleId }}</span>
                      <span v-if="detail.ruleName" class="detail-rule-name">{{ detail.ruleName }}</span>
                    </button>
                    <template v-else>
                      <span class="mono">#{{ detail.ruleId }}</span>
                      <span v-if="detail.ruleName" class="detail-rule-name">{{ detail.ruleName }}</span>
                    </template>
                  </template>
                  <span v-else class="muted">未关联规则</span>
                </dd>
              </div>
              <div class="detail-field">
                <dt>规则所有者</dt>
                <dd>
                  <span v-if="detail.ruleOwner">{{ actorLabel(detail.ruleOwner) }}</span>
                  <span v-else class="muted">-</span>
                </dd>
              </div>
            </dl>
          </section>

          <section v-if="diagnostics" class="detail-section">
            <div class="pt-sec-head">
              <h2>候选规则与失败条件</h2>
              <span class="cnt">
                共 {{ diagnostics.totalCandidates ?? (diagnostics.candidates || []).length }} 条候选
                <template v-if="diagnostics.matchedRuleId"> · 命中 #{{ diagnostics.matchedRuleId }}</template>
                <template v-else-if="diagnostics.hint"> · {{ diagnostics.hint }}</template>
              </span>
            </div>
            <EmptyState
              v-if="!(diagnostics.candidates || []).length"
              plain
              icon="search"
              title="没有候选规则"
              description="没有类名/方法名或路径匹配的候选规则。"
            />
            <div
              v-for="candidate in diagnostics.candidates || []"
              :key="candidate.ruleId"
              class="candidate"
              :class="{ 'is-matched': candidate.matched }"
            >
              <div class="candidate-head">
                <div class="candidate-title">
                  <span class="mono candidate-id">#{{ candidate.ruleId }}</span>
                  <span>{{ candidate.ruleName }}</span>
                </div>
                <div class="candidate-actions">
                  <StatusTag :status="candidate.matched ? 'success' : 'danger'" :label="candidate.matched ? '命中' : '未命中'" />
                  <el-button v-if="candidate.ruleId" link type="primary" size="small" @click="editCandidate(candidate)">
                    编辑规则
                  </el-button>
                </div>
              </div>
              <div v-if="candidate.failedConditions?.length" class="condition-list">
                <div v-for="(condition, index) in candidate.failedConditions" :key="index" class="condition">
                  <div class="condition-head">
                    <PtBadge tone="warn">{{ condition.type }}</PtBadge>
                    <code>{{ condition.key }}</code>
                  </div>
                  <div class="condition-compare">
                    <div class="condition-value">
                      <span>期望</span>
                      <code>{{ condition.expected ?? '-' }}</code>
                    </div>
                    <div class="condition-value">
                      <span>实际</span>
                      <code>{{ condition.actual ?? '-' }}</code>
                    </div>
                  </div>
                  <p class="condition-message">{{ condition.message }}</p>
                </div>
              </div>
              <div v-else class="candidate-ok">没有失败条件</div>
            </div>
          </section>

          <section class="detail-section">
            <div class="pt-sec-head">
              <h2>请求 / 响应 diff</h2>
              <span class="cnt">
                <span class="diff-added">+{{ bodyDiff.added }}</span>
                <span class="diff-removed">-{{ bodyDiff.removed }}</span>
              </span>
            </div>
            <div class="diff-card">
              <div class="diff-head">
                <span class="diff-side-label"><i class="diff-dot is-request" />请求体</span>
                <span class="diff-side-label"><i class="diff-dot is-response" />响应摘要</span>
              </div>
              <div v-if="!bodyDiff.rows.length" class="diff-empty">请求体与响应摘要都为空</div>
              <div v-else class="diff-body">
                <div v-for="(line, index) in bodyDiff.rows" :key="index" class="diff-row" :class="`is-${line.type}`">
                  <div class="diff-cell">
                    <span class="diff-no">{{ line.leftNo }}</span>
                    <code>{{ line.left }}</code>
                  </div>
                  <div class="diff-cell">
                    <span class="diff-no">{{ line.rightNo }}</span>
                    <code>{{ line.right }}</code>
                  </div>
                </div>
              </div>
              <p v-if="bodyDiff.truncated" class="diff-note">内容超过 {{ DIFF_LINE_LIMIT }} 行，diff 仅比较前 {{ DIFF_LINE_LIMIT }} 行。</p>
            </div>
          </section>

          <div class="detail-duo">
            <section class="detail-section">
              <div class="pt-sec-head"><h2>请求地址</h2></div>
              <pre class="json-box compact">{{ httpMockUrl || '-' }}</pre>
            </section>
            <section class="detail-section">
              <div class="pt-sec-head"><h2>请求摘要</h2></div>
              <pre class="json-box compact">{{ detail.requestSummary || '-' }}</pre>
            </section>
          </div>

          <section class="detail-section">
            <div class="pt-sec-head">
              <h2>请求头（敏感值脱敏）</h2>
              <span class="cnt">{{ requestHeaderEntries.length }} 项</span>
            </div>
            <div v-if="requestHeaderEntries.length" class="header-table">
              <div v-for="entry in requestHeaderEntries" :key="entry.key" class="header-row">
                <button
                  v-if="entry.name"
                  type="button"
                  class="header-name mono header-filter-trigger"
                  title="按这个请求头名筛选"
                  @click="filterByHeader(entry.name, '')"
                >{{ entry.name }}</button>
                <span v-else class="header-name mono">（无名称）</span>
                <button
                  v-if="entry.value"
                  type="button"
                  class="header-value mono header-filter-trigger"
                  title="按这个请求头值筛选"
                  @click="filterByHeader(entry.name, entry.value)"
                >{{ entry.value }}</button>
                <span v-else class="header-value mono">-</span>
              </div>
            </div>
            <p v-else class="muted">无请求头</p>
          </section>
        </div>
      </section>

      <section v-else class="md-detail-panel">
        <div class="md-empty">
          <div class="md-empty-icon"><PtIcon name="file" :size="20" /></div>
          <h3>选择一条调用记录</h3>
          <p>右侧会展示请求上下文、命中或未命中原因、候选规则失败条件以及请求/响应 diff。</p>
          <div class="md-empty-actions">
            <el-button @click="router.push(sectionPath('debug'))">前往调试台</el-button>
          </div>
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换记录 · <kbd>Esc</kbd> 取消选中</div>
        </div>
      </section>
    </div>

    <el-dialog v-model="replayVisible" :title="`重放结果 · ${replayScope}`" width="680px">
      <LoadingSkeleton v-if="replayLoading" :rows="4" />
      <template v-else>
        <p class="replay-note">
          HTTP 真实走 Mock 链路，会留下新日志与证据头；MQ 向原主题重新发布消息；方法记录按当前规则推演，不产生新日志；
          缓存 get 记录按当前环境重读一次（同样留下新日志），写记录不自动重放、直接给出该 key 的现状。
        </p>
        <div
          v-for="(item, index) in replayPrepared"
          :key="index"
          class="replay-row"
          :class="`is-${item.view.tone}`"
        >
          <div class="replay-row-head">
            <PtBadge :tone="replayBadgeTone(item.view.tone)">{{ item.raw.type }}</PtBadge>
            <strong class="replay-row-title">{{ item.view.title }}</strong>
            <span class="mono replay-row-target">{{ item.raw.target || ('#' + item.raw.logId) }}</span>
          </div>
          <dl class="replay-lines">
            <div v-for="(entry, i) in item.view.lines" :key="i" class="replay-line">
              <dt>{{ entry.label }}</dt>
              <dd class="mono">{{ entry.value }}</dd>
            </div>
          </dl>
          <div v-if="item.view.candidates && item.view.candidates.length" class="replay-candidates">
            <div
              v-for="candidate in item.view.candidates"
              :key="candidate.ruleId"
              class="replay-candidate"
              :class="{ 'is-matched': candidate.matched }"
            >
              <span class="mono">#{{ candidate.ruleId }}</span>
              <span>{{ candidate.ruleName }}</span>
              <PtBadge :tone="candidate.matched ? 'ok' : 'danger'">{{ candidate.matched ? '将命中' : '不命中' }}</PtBadge>
              <span v-if="candidate.failedConditions && candidate.failedConditions.length" class="replay-candidate-reason">
                {{ candidate.failedConditions[0].message }}
              </span>
              <el-button
                v-if="candidate.ruleId && ['METHOD'].includes(String(item.raw.type))"
                link
                type="primary"
                size="small"
                @click="router.push({ path: sectionPath('method-rules'), query: { editRuleId: candidate.ruleId, returnTo: origin } })"
              >
                编辑规则
              </el-button>
            </div>
          </div>
          <div class="replay-row-actions">
            <el-button v-if="item.view.traceId" link type="primary" size="small" @click="viewReplayTrace(item.view)">
              查看本次重放的新日志
            </el-button>
            <el-button v-if="item.view.topicId" link type="primary" size="small" @click="viewReplayTopic(item.view)">
              到 MQ 工作台看消息
            </el-button>
            <el-button
              v-if="item.view.cacheKey"
              link
              type="primary"
              size="small"
              @click="router.push({ path: sectionPath('cache'), query: { key: item.view.cacheKey, returnTo: origin } })"
            >
              到缓存工作台看这个 key
            </el-button>
          </div>
        </div>
      </template>
      <template #footer>
        <el-button size="small" @click="replayVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <TraceExplainDialog
      v-model="traceVisible"
      :project-id="store.currentId"
      :initial-trace-id="traceInitialId"
    />
  </div>
</template>

<style scoped>
.filter-select {
  width: 132px;
}

.trace-filter {
  width: 210px;
}

.instance-filter {
  width: 170px;
}

.trace-link {
  max-width: 132px;
  overflow: hidden;
  font-size: var(--pt-font-xs);
}

.trace-link :deep(span) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.result-count {
  margin-right: 2px;
  font-size: 11.5px;
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  white-space: nowrap;
}

:deep(.el-table__row) {
  cursor: pointer;
}

.row-chev-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  border: none;
  border-radius: 5px;
  background: transparent;
  color: var(--pt-faint);
  cursor: pointer;
}

.row-chev-btn:hover {
  background: var(--pt-panel-2);
  color: var(--pt-accent-text);
}

.detail-summary {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  margin-bottom: 14px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 9px;
  background: var(--pt-row-hover);
}

.detail-trace {
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--pt-accent-text);
  font-size: 11.5px;
}

.detail-meta {
  margin-left: auto;
  font-size: 11.5px;
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.rule-id {
  color: var(--pt-muted);
}

.rule-label {
  margin-left: 6px;
  color: var(--pt-muted);
}

.num-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.num-cell small {
  color: var(--pt-muted);
}

.time-cell {
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.pagination-row {
  display: flex;
  justify-content: flex-end;
}

.detail-section {
  margin-top: 20px;
}

.detail-section .pt-sec-head {
  margin-bottom: 8px;
}

.detail-section .pt-sec-head h2 {
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.detail-section .pt-sec-head .cnt {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.detail-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 0;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  overflow: hidden;
}

.detail-field {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
  padding: 10px 14px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.detail-field:last-child {
  border-bottom: none;
}

.detail-field.wide {
  grid-column: 1 / -1;
}

.detail-field dt {
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.detail-field dd {
  margin: 0;
  min-width: 0;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--pt-text);
  overflow-wrap: anywhere;
}

.detail-rule-name {
  margin-left: 8px;
  font-weight: 400;
  color: var(--pt-muted);
}

.detail-actions {
  display: flex;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-4);
}

.candidate {
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  margin-bottom: var(--pt-space-2);
}

.candidate.is-matched {
  border-color: var(--pt-ok-line);
  box-shadow: inset 2px 0 0 var(--pt-ok);
}

.candidate-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
}

.candidate-title {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--pt-text);
}

.candidate-id {
  color: var(--pt-accent-text);
}

.candidate-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
}

.candidate-ok {
  margin-top: 8px;
  font-size: 12px;
  color: var(--pt-faint);
}

.condition-list {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px dashed var(--pt-line-soft);
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.condition {
  padding: 8px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-sm);
  background: var(--pt-bg);
  font-size: var(--pt-font-xs);
}

.condition-head {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.condition-head code {
  font-size: 11px;
  color: var(--pt-muted);
  overflow-wrap: anywhere;
}

.condition-compare {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin-top: 7px;
}

.condition-value {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.condition-value span {
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.condition-value code {
  padding: 3px 6px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 6px;
  background: var(--pt-panel);
  color: var(--pt-text);
  font-size: 11px;
  overflow-wrap: anywhere;
}

.condition-message {
  margin: 6px 0 0;
  font-size: 11.5px;
  line-height: 1.55;
  color: var(--pt-muted);
}

.diff-card {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  overflow: hidden;
}

.diff-head {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  border-bottom: 1px solid var(--pt-line-soft);
  background: var(--pt-thead);
}

.diff-side-label {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 7px 12px;
  font-size: 10.5px;
  font-weight: 600;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.diff-side-label + .diff-side-label {
  border-left: 1px solid var(--pt-line-soft);
}

.diff-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.diff-dot.is-request {
  background: var(--pt-accent);
}

.diff-dot.is-response {
  background: var(--pt-ok);
}

.diff-body {
  max-height: 360px;
  overflow: auto;
}

.diff-row {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  font-family: var(--pt-mono);
  font-size: 11px;
  line-height: 1.6;
}

.diff-cell {
  display: flex;
  gap: 8px;
  min-width: 0;
  padding: 1px 10px;
  border-left: 1px solid var(--pt-line-soft);
}

.diff-cell:first-child {
  border-left: none;
}

.diff-no {
  width: 24px;
  flex: none;
  padding-top: 1px;
  text-align: right;
  font-size: 10px;
  color: var(--pt-faint);
  user-select: none;
}

.diff-cell code {
  min-width: 0;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  color: var(--pt-text);
}

.diff-row.is-removed .diff-cell:first-child {
  background: var(--pt-p0-soft);
}

.diff-row.is-removed .diff-cell:first-child .diff-no {
  color: var(--pt-p0-text);
}

.diff-row.is-added .diff-cell:last-child {
  background: var(--pt-ok-soft);
}

.diff-row.is-added .diff-cell:last-child .diff-no {
  color: var(--pt-ok-text);
}

.diff-row.is-added .diff-cell:first-child,
.diff-row.is-removed .diff-cell:last-child {
  background: var(--pt-bg);
}

.diff-empty {
  padding: 22px 14px;
  text-align: center;
  font-size: 12px;
  color: var(--pt-faint);
}

.diff-note {
  margin: 0;
  padding: 7px 12px;
  border-top: 1px solid var(--pt-line-soft);
  background: var(--pt-row-hover);
  font-size: 11px;
  color: var(--pt-faint);
}

.diff-added {
  color: var(--pt-ok-text);
}

.diff-removed {
  color: var(--pt-p0-text);
}

.detail-duo {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}

.detail-duo .detail-section {
  min-width: 0;
}

.json-box.compact {
  max-height: 120px;
  font-size: 10.5px;
}

.header-table {
  border: 1px solid var(--pt-border);
  border-radius: var(--pt-radius-sm, 6px);
  overflow: hidden;
  font-size: 11px;
}

.header-row {
  display: grid;
  grid-template-columns: minmax(120px, 34%) minmax(0, 1fr);
  gap: var(--pt-space-2);
  padding: 6px 10px;
  border-top: 1px solid var(--pt-border);
  background: var(--pt-surface);
}

.header-row:first-child {
  border-top: none;
}

.header-name {
  color: var(--pt-faint);
  word-break: break-all;
}

.header-filter-trigger.header-name {
  color: var(--pt-faint);
}

.header-value {
  color: var(--pt-text);
  word-break: break-all;
}

.log-instance-filter,
.log-header-filter {
  margin-top: var(--pt-space-2);
}

.header-filter-trigger {
  padding: 0;
  border: 0;
  background: none;
  text-align: left;
  cursor: pointer;
  font: inherit;
}

.header-filter-trigger:hover,
.header-filter-trigger:focus-visible {
  color: var(--pt-accent-text);
  text-decoration: underline;
}

.log-filter-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--pt-space-2);
  margin-bottom: var(--pt-space-2);
}

.log-filter-select {
  width: 100%;
}

.log-instance-filter,
.log-batch-filter {
  margin-top: var(--pt-space-2);
}

.log-filter-error {
  margin: -2px 0 var(--pt-space-2);
  color: var(--pt-p0-text);
  font-size: 11px;
}

.log-filter-actions {
  display: flex;
  flex-wrap: wrap;
  gap: var(--pt-space-1);
  margin-bottom: var(--pt-space-2);
}

.log-filter-actions .el-button + .el-button {
  margin-left: 0;
}

.log-filter-hint {
  margin: 0 0 var(--pt-space-2);
  color: var(--pt-faint);
  font-size: 11px;
  line-height: 1.5;
}

.log-miss-reason {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.log-open {
  display: inline-flex;
  align-items: center;
  align-self: center;
  flex: none;
  color: var(--pt-faint);
  opacity: 0;
  transform: translateX(-2px);
  transition:
    opacity var(--pt-dur-fast) var(--pt-ease-out),
    transform var(--pt-dur-fast) var(--pt-ease-out);
}

.md-item:hover .log-open,
.md-item:focus-visible .log-open,
.md-item.is-active .log-open {
  opacity: 1;
  transform: none;
}

@media (hover: none) {
  .log-open {
    opacity: 0.7;
    transform: none;
  }
}

.log-rule-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  min-width: 0;
  max-width: 100%;
  padding: 0 4px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--pt-accent-text);
  font: inherit;
  font-size: 11px;
  line-height: 15px;
  text-align: left;
  cursor: pointer;
}

.log-rule-link:hover,
.log-rule-link:focus-visible {
  background: var(--pt-accent-soft);
  text-decoration: underline;
}

.log-rule-link > span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.log-rule-link > span:first-child {
  flex: none;
}

.log-type-dot {
  flex: none;
  width: 7px;
  height: 7px;
  margin-top: 6px;
  border-radius: 50%;
  background: var(--pt-text-disabled);
}

.log-type-dot.is-http {
  background: var(--pt-accent);
}

.log-type-dot.is-method {
  background: var(--pt-purple);
}

.log-type-dot.is-mq {
  background: var(--pt-info);
}

.log-type-dot.is-cache {
  background: var(--pt-p2);
}

.log-detail-title {
  margin: 6px 0 0;
  font-size: 17px;
  line-height: 1.35;
  font-weight: 650;
  color: var(--pt-text);
  overflow-wrap: anywhere;
}

.log-detail-actions {
  padding: 10px var(--pt-space-5);
  border-bottom: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}

.log-detail-body {
  padding-top: var(--pt-space-4);
}

.md-list-foot :deep(.el-pagination) {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  align-items: center;
  row-gap: 6px;
  white-space: normal;
}

/* The fixed 300px sidebar cannot fit the size selector and pager on one line:
   give the selector its own centered row and keep the pager on the second. */
@media (min-width: 1101px) {
  .md-list-foot :deep(.el-pagination__sizes) {
    flex: 0 0 100%;
    margin-left: 0;
    display: flex;
    justify-content: center;
  }

  .md-list-foot :deep(.el-pagination .btn-prev) {
    margin-left: 0;
  }
}

/* —— 一键重放（R4）—— */
.log-replay-bar {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-2);
}

.log-replay-count {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.log-replay-check {
  align-self: center;
  flex: none;
}

.replay-note {
  margin: 0 0 var(--pt-space-3);
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  line-height: 1.6;
}

.replay-row {
  border: 1px solid var(--pt-border, rgba(15, 23, 42, 0.1));
  border-radius: var(--pt-radius-md, 10px);
  padding: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
  background: var(--pt-surface, transparent);
}

.replay-row.is-success {
  border-color: rgba(22, 163, 74, 0.35);
}

.replay-row.is-warning {
  border-color: rgba(217, 119, 6, 0.4);
}

.replay-row-head {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-2);
}

.replay-row-title {
  font-size: var(--pt-font-sm, 13px);
}

.replay-row-target {
  margin-left: auto;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  max-width: 46%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.replay-lines {
  margin: 0;
  display: grid;
  gap: 4px;
}

.replay-line {
  display: grid;
  grid-template-columns: 96px 1fr;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
}

.replay-line dt {
  color: var(--pt-faint);
}

.replay-line dd {
  margin: 0;
  word-break: break-all;
  white-space: pre-wrap;
}

.replay-candidates {
  margin-top: var(--pt-space-2);
  display: grid;
  gap: 6px;
}

.replay-candidate {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-size: var(--pt-font-xs);
  padding: 4px 8px;
  border-radius: 8px;
  background: rgba(15, 23, 42, 0.04);
}

.replay-candidate.is-matched {
  background: rgba(22, 163, 74, 0.1);
}

.replay-candidate-reason {
  color: var(--pt-faint);
}

.replay-row-actions {
  display: flex;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-2);
}


@media (max-width: 760px) {
  .detail-grid,
  .detail-duo {
    grid-template-columns: 1fr;
  }

  .detail-field.wide {
    grid-column: auto;
  }

  .condition-compare {
    grid-template-columns: 1fr;
  }

  .detail-meta {
    margin-left: 0;
  }

  .log-detail-actions {
    padding-left: var(--pt-space-4);
    padding-right: var(--pt-space-4);
  }
}
</style>
