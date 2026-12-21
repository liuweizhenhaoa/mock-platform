<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import { useDeepLinkStore } from '../store/deepLink'
import { getHealth } from '../api/system'
import { listAgents } from '../api/projects'
import { getActiveRules } from '../api/collaboration'
import { listLogs } from '../api/logs'
import { listHttpRules } from '../api/httpRules'
import { listMethodRules } from '../api/methodRules'
import { describeApiError } from '../api/client'
import { mockBaseUrl, environmentHint } from '../utils/endpoint'
import { buildAccessSnippets } from '../utils/mockAccess'
import { isTemplateRule } from '../utils/rulePrecedence'
import { logMissText } from '../utils/missReason'
import { extractBatchNo } from '../utils/deepLink'
import { formatDateTime, formatTime } from '../utils/time'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import DeepLinkBanner from '../components/DeepLinkBanner.vue'
import PlatformJumpLinks from '../components/PlatformJumpLinks.vue'

const store = useProjectStore()
const deepLink = useDeepLinkStore()
const route = useRoute()
const router = useRouter()

const service = ref({ status: 'loading', service: '', projects: null, detail: '' })
const activeSummary = ref(null)
const activeError = ref('')
const agents = ref([])
const agentsError = ref('')
const recentLogs = ref([])
const hourLogs = ref([])
const allRules = ref([])
const rulesError = ref('')
const loading = ref(false)
const loadError = ref('')
const expandedId = ref(null)
const chartMode = ref('24h')
const chartHovered = ref('')
const chartSelected = ref('')

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode)
const isProduction = computed(() => store.isProduction)
const isDemo = computed(() => project.value?.code === 'DEMO')
const onboardingDismissed = ref(localStorage.getItem('mock-onboarding-dismissed') === '1')
const hasOwnProject = computed(() =>
  store.projects.some((item) =>
    item.code !== 'DEMO' && ['OWNER', 'ADMIN'].includes(item.access)
  )
)
// First run: only the seeded Demo project is visible. The guide disappears as
// soon as the user owns a real project or dismisses it.
const showOnboarding = computed(() =>
  Boolean(project.value) && isDemo.value && !hasOwnProject.value && !onboardingDismissed.value
)

const environmentAgents = computed(() =>
  agents.value.filter((agent) => !environmentCode.value || agent.environment === environmentCode.value)
)
const onlineAgents = computed(() => environmentAgents.value.filter((agent) => agent.online).length)

const serviceText = computed(() =>
  service.value.status === 'up' ? '运行中' : service.value.status === 'down' ? '不可用' : '检测中'
)
const serviceSub = computed(() => {
  if (service.value.status === 'up') {
    return `${service.value.service || 'mock-platform'} · ${service.value.projects ?? 0} 个项目`
  }
  if (service.value.status === 'down') return service.value.detail || '无法连接后端服务'
  return '正在检查后端健康状态'
})

const hourStats = computed(() => {
  const cutoff = Date.now() - 60 * 60 * 1000
  const items = hourLogs.value.filter((log) => {
    const time = new Date(log.createdAt).getTime()
    return Number.isFinite(time) && time >= cutoff
  })
  const matched = items.filter((log) => log.matched).length
  return { matched, unmatched: items.length - matched, total: items.length }
})
const hitRate = computed(() =>
  hourStats.value.total ? Math.round((hourStats.value.matched / hourStats.value.total) * 100) : null
)

function isExpired(rule) {
  return Boolean(rule?.expiresAt) && new Date(rule.expiresAt).getTime() < Date.now()
}

const environmentRuleStats = computed(() => {
  if (rulesError.value) return { total: null, enabled: null }
  const environmentId = store.currentEnvironmentId
  if (!environmentId) return { total: 0, enabled: 0 }
  const rules = allRules.value.filter((rule) =>
    String(rule.environmentId) === String(environmentId) && !isTemplateRule(rule)
  )
  return {
    total: rules.length,
    enabled: rules.filter((rule) => rule.enabled && !isExpired(rule)).length
  }
})

const ruleEnableRate = computed(() => {
  const { total, enabled } = environmentRuleStats.value
  if (total === null || !total) return null
  return Math.round((enabled / total) * 100)
})

const probeRate = computed(() =>
  environmentAgents.value.length
    ? Math.round((onlineAgents.value / environmentAgents.value.length) * 100)
    : null
)

const progressRows = computed(() => {
  const ruleStats = environmentRuleStats.value
  return [
    {
      key: 'rules',
      title: '规则启用率',
      icon: 'shield',
      tone: 'accent',
      rate: ruleEnableRate.value,
      detail: ruleStats.total === null
        ? '规则统计加载失败'
        : ruleStats.total
          ? `${ruleStats.enabled} / ${ruleStats.total} 条启用且未过期`
          : '当前环境暂无规则',
      empty: !ruleStats.total,
      section: 'active-rules'
    },
    {
      key: 'hit',
      title: '近 1 小时命中率',
      icon: 'zap',
      tone: 'ok',
      rate: hitRate.value,
      detail: hourStats.value.total
        ? `${hourStats.value.matched} / ${hourStats.value.total} 次命中`
        : '近 1 小时暂无调用',
      empty: !hourStats.value.total,
      section: 'logs'
    },
    {
      key: 'probe',
      title: '探针覆盖率',
      icon: 'target',
      tone: 'purple',
      rate: probeRate.value,
      detail: agentsError.value
        ? '探针状态加载失败'
        : environmentAgents.value.length
          ? `${onlineAgents.value} / ${environmentAgents.value.length} 个在线`
          : '当前环境未注册探针',
      empty: !environmentAgents.value.length,
      section: 'agent'
    }
  ]
})

function bucketStart(date, hourly) {
  const copy = new Date(date)
  if (hourly) copy.setMinutes(0, 0, 0)
  else copy.setHours(0, 0, 0, 0)
  return copy
}

const chartBuckets = computed(() => {
  const hourly = chartMode.value === '24h'
  const count = hourly ? 24 : 7
  const anchor = bucketStart(new Date(), hourly)
  const now = new Date()

  const starts = Array.from({ length: count }, (_, index) => {
    const offset = count - 1 - index
    const date = new Date(anchor)
    if (hourly) date.setHours(anchor.getHours() - offset)
    else date.setDate(anchor.getDate() - offset)
    return date
  })

  const counts = new Map(starts.map((date) => [date.toISOString(), { hit: 0, miss: 0 }]))
  for (const log of hourLogs.value) {
    const time = new Date(log.createdAt).getTime()
    if (!Number.isFinite(time) || time > now.getTime() + 60 * 1000) continue
    const start = bucketStart(new Date(time), hourly)
    const bucket = counts.get(start.toISOString())
    if (!bucket) continue
    if (log.matched) bucket.hit += 1
    else bucket.miss += 1
  }

  const rows = starts.map((date, index) => {
    const { hit, miss } = counts.get(date.toISOString())
    const total = hit + miss
    const hour = `${String(date.getHours()).padStart(2, '0')}:00`
    const day = `${date.getMonth() + 1}-${String(date.getDate()).padStart(2, '0')}`
    return {
      key: date.toISOString(),
      hit,
      miss,
      total,
      rate: total ? Math.round((hit / total) * 100) : null,
      fullLabel: hourly
        ? `${date.getMonth() + 1} 月 ${date.getDate()} 日 ${hour}`
        : `${date.getMonth() + 1} 月 ${date.getDate()} 日`,
      axisLabel: hourly
        ? (index % 4 === 0 || index === count - 1 ? `${String(date.getHours()).padStart(2, '0')}时` : '')
        : day,
      hourly
    }
  })

  const peak = Math.max(1, ...rows.map((row) => row.total))
  return rows.map((row) => ({
    ...row,
    heightPct: row.total ? Math.max(3, Math.round((row.total / peak) * 100)) : 0,
    hitPct: row.total ? Math.round((row.hit / row.total) * 1000) / 10 : 0,
    missPct: row.total ? Math.round((row.miss / row.total) * 1000) / 10 : 0,
    peak
  }))
})

const chartTotals = computed(() => chartBuckets.value.reduce((totals, bucket) => ({
  hit: totals.hit + bucket.hit,
  miss: totals.miss + bucket.miss,
  total: totals.total + bucket.total
}), { hit: 0, miss: 0, total: 0 }))

const chartPeak = computed(() => Math.max(0, ...chartBuckets.value.map((bucket) => bucket.total)))
const activeChartKey = computed(() => chartHovered.value || chartSelected.value)

function setChartMode(next) {
  if (chartMode.value === next) return
  chartMode.value = next
  chartHovered.value = ''
  chartSelected.value = ''
}

function toggleChartBucket(bucket) {
  chartSelected.value = chartSelected.value === bucket.key ? '' : bucket.key
}

function chartAriaLabel(bucket) {
  return `${bucket.fullLabel}：调用 ${bucket.total} 次，命中 ${bucket.hit} 次，未命中 ${bucket.miss} 次`
}

const mockBase = computed(() => mockBaseUrl(project.value?.code))
const isDefaultEnvironment = computed(() => environment.value?.isDefault === true)
const accessSnippets = computed(() => buildAccessSnippets({
  projectCode: project.value?.code,
  path: '/api/example',
  method: 'GET',
  envCode: environmentCode.value,
  isDefaultEnvironment: isDefaultEnvironment.value
}))

function sectionPath(section) {
  if (route.meta.scoped) {
    return `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
  }
  return {
    overview: '/',
    debug: '/debug',
    'active-rules': '/active-rules',
    'http-rules': '/http-rules',
    logs: '/logs'
  }[section] || '/'
}

async function loadService() {
  try {
    const { data } = await getHealth()
    service.value = {
      status: data?.status === 'UP' ? 'up' : 'down',
      service: data?.service || 'mock-platform',
      projects: data?.projects ?? null,
      detail: data?.status === 'UP' ? '' : '后端上报状态异常'
    }
  } catch (error) {
    service.value = { status: 'down', service: '', projects: null, detail: describeApiError(error, '无法连接后端服务') }
  }
}

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  expandedId.value = null
  chartHovered.value = ''
  chartSelected.value = ''
  const environment = environmentCode.value || undefined
  const [activeResult, agentsResult, recentResult, hourResult, httpRulesResult, methodRulesResult] = await Promise.allSettled([
    getActiveRules(store.currentId, environment),
    listAgents(store.currentId),
    listLogs(store.currentId, { environment, type: 'HTTP', page: 0, size: 20 }),
    listLogs(store.currentId, { environment, type: 'HTTP', page: 0, size: 200 }),
    listHttpRules(store.currentId),
    listMethodRules(store.currentId)
  ])

  if (activeResult.status === 'fulfilled') {
    activeSummary.value = activeResult.value.data || { activeCount: 0, notMineCount: 0 }
    activeError.value = ''
  } else {
    activeSummary.value = null
    activeError.value = describeApiError(activeResult.reason, '生效规则加载失败')
  }

  if (agentsResult.status === 'fulfilled') {
    agents.value = agentsResult.value.data || []
    agentsError.value = ''
  } else {
    agents.value = []
    agentsError.value = describeApiError(agentsResult.reason, '探针状态加载失败')
  }

  if (recentResult.status === 'fulfilled') {
    recentLogs.value = recentResult.value.data?.content || []
  } else {
    recentLogs.value = []
    loadError.value = describeApiError(recentResult.reason, '最近调用加载失败')
  }
  hourLogs.value = hourResult.status === 'fulfilled'
    ? hourResult.value.data?.content || []
    : recentLogs.value

  if (httpRulesResult.status === 'fulfilled' && methodRulesResult.status === 'fulfilled') {
    allRules.value = [
      ...(httpRulesResult.value.data || []),
      ...(methodRulesResult.value.data || [])
    ]
    rulesError.value = ''
  } else {
    allRules.value = []
    rulesError.value = describeApiError(
      httpRulesResult.status === 'rejected' ? httpRulesResult.reason : methodRulesResult.reason,
      '规则统计加载失败'
    )
  }

  loading.value = false
}

async function reload() {
  await Promise.all([loadService(), load()])
}

watch(
  () => [store.currentId, store.currentEnvironmentId],
  () => reload(),
  { immediate: true }
)

function go(section, query) {
  router.push({ path: sectionPath(section), query })
}

function toggle(log) {
  expandedId.value = expandedId.value === log.id ? null : log.id
}

function formatClock(value) {
  if (!value) return '-'
  return formatTime(value)
}

function formatFullTime(value) {
  return value ? formatDateTime(value) : '-'
}

function methodOf(log) {
  if (log.httpMethod) return log.httpMethod
  const match = /^([A-Z]+)\s+/.exec(log.target || '')
  return match ? match[1] : 'HTTP'
}

function pathOf(log) {
  if (log.requestPath) return log.requestPath
  const target = (log.target || '').replace(/^[A-Z]+\s+/, '')
  return target || '/'
}

function statusCode(log) {
  const match = /^\s*(\d{3})\b/.exec(log.responseSummary || '')
  return match ? match[1] : ''
}

function codeClass(log) {
  const code = Number(statusCode(log))
  if (!code) return 'code-none'
  if (code >= 500) return 'code-danger'
  if (code >= 400) return 'code-warning'
  return 'code-success'
}

function prettyResponse(log) {
  const raw = log.responseSummary || ''
  const body = raw.replace(/^\s*\d{3}\s*/, '')
  if (!body) return '-'
  try {
    return JSON.stringify(JSON.parse(body), null, 2)
  } catch (error) {
    return body
  }
}

function missText(log) {
  return logMissText(log)
}

function missReasons(log) {
  if (!log.diagnostics) return []
  try {
    const diagnostics = JSON.parse(log.diagnostics)
    const reasons = []
    for (const candidate of diagnostics.candidates || []) {
      for (const failure of candidate.failedConditions || []) {
        if (failure.message) reasons.push(failure.message)
      }
    }
    return reasons.slice(0, 4)
  } catch (error) {
    return []
  }
}

function logBatchNo(log) {
  return extractBatchNo({
    tradeBatch: log?.tradeBatch,
    headerText: log?.requestHeaders,
    body: log?.responseSummary || log?.requestBody
  })
}

function clearDeepLinkContext() {
  deepLink.clear()
  const query = { ...route.query }
  let changed = false
  for (const key of ['batch', 'traceId', 'runId']) {
    if (key in query) {
      delete query[key]
      changed = true
    }
  }
  if (changed) router.replace({ path: route.path, query })
}

function saveAsRule(log) {
  router.push({
    path: sectionPath('http-rules'),
    query: {
      new: '1',
      method: methodOf(log),
      path: pathOf(log),
      fromLogId: log.id
    }
  })
}

function openDebug(log) {
  router.push({
    path: sectionPath('debug'),
    query: {
      method: methodOf(log),
      path: pathOf(log),
      query: log.requestQuery || '',
      headers: log.requestHeaders || '',
      body: log.requestBody || '',
      autoSend: '1',
      traceId: log.traceId || ''
    }
  })
}

async function copyBaseUrl() {
  if (!mockBase.value) return
  try {
    await navigator.clipboard.writeText(mockBase.value)
    ElMessage.success('Mock 基地址已复制')
  } catch (error) {
    ElMessage.warning(`复制失败，请手动选择：${mockBase.value}`)
  }
}

function dismissOnboarding() {
  onboardingDismissed.value = true
  try {
    localStorage.setItem('mock-onboarding-dismissed', '1')
  } catch (error) {
    // Private mode may reject storage; the banner still hides for this session.
  }
}

function startOnboardingProject() {
  router.push('/projects?new=1')
}

function startOnboardingRule() {
  go('http-rules', { new: '1' })
}

async function copyOnboardingAddress() {
  if (!mockBase.value) {
    ElMessage.warning('当前项目还没有可复制的 Mock 地址')
    return
  }
  const envCode = store.currentEnvironmentCode || 'dev'
  try {
    await navigator.clipboard.writeText(mockBase.value)
    ElMessage.success(`Mock 地址已复制；调用时显式带 X-Mock-Env: ${envCode}`)
  } catch (error) {
    ElMessage.warning(`复制失败，请手动选择：${mockBase.value}`)
  }
}

async function copyAccessSnippet(kind) {
  const text = accessSnippets.value[kind]
  if (!text) {
    ElMessage.warning('选择项目与环境后才能生成接入片段')
    return
  }
  const labels = {
    url: 'URL 已复制',
    curl: 'curl 已复制（含 X-Mock-Env）',
    fetch: 'fetch 已复制（含 X-Mock-Env）'
  }
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(labels[kind] || '接入片段已复制')
  } catch (error) {
    ElMessage.warning(`复制失败，请手动选择：${text}`)
  }
}
</script>

<template>
  <div class="page workbench">
    <PageHeader title="运行工作台" subtitle="当前环境的服务状态、最近调用与快捷入口">
      <template #actions>
        <span v-if="isDemo" class="pt-badge pt-badge--warn">示例项目</span>
        <el-button :loading="loading" @click="reload">刷新</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="environment" />

    <DeepLinkBanner hint="来自跨平台链接，已存入全局上下文" @clear="clearDeepLinkContext" />

    <section v-if="showOnboarding" class="onboarding" aria-labelledby="onboarding-title">
      <header class="onboarding-head">
        <div>
          <span class="onboarding-kicker">开始使用</span>
          <h2 id="onboarding-title">三步把你的第一个 Mock 接上</h2>
          <p>当前只有示例项目 Demo。按顺序完成下面三步，或者直接点任意一步开始。</p>
        </div>
        <el-button text size="small" @click="dismissOnboarding">暂时跳过</el-button>
      </header>
      <div class="onboarding-steps">
        <button type="button" class="onboarding-step" @click="startOnboardingProject">
          <span class="onboarding-index">1</span>
          <span class="onboarding-copy">
            <b>新建项目</b>
            <small>给你的服务建项目，自动得到默认环境</small>
          </span>
          <PtIcon name="arrow" :size="14" class="onboarding-arrow" />
        </button>
        <button type="button" class="onboarding-step" @click="startOnboardingRule">
          <span class="onboarding-index">2</span>
          <span class="onboarding-copy">
            <b>新建规则</b>
            <small>先写方法与路径，再配返回；可一键带入 /pay 示例</small>
          </span>
          <PtIcon name="arrow" :size="14" class="onboarding-arrow" />
        </button>
        <button type="button" class="onboarding-step" @click="copyOnboardingAddress">
          <span class="onboarding-index">3</span>
          <span class="onboarding-copy">
            <b>复制地址调用</b>
            <small class="mono">{{ mockBase || '选择项目后生成' }} · X-Mock-Env: {{ store.currentEnvironmentCode || 'dev' }}</small>
          </span>
          <PtIcon name="arrow" :size="14" class="onboarding-arrow" />
        </button>
      </div>
    </section>

    <section class="pt-cards" aria-label="当前环境关键指标">
      <div class="pt-stat">
        <div class="pt-stat-label"><PtIcon name="activity" :size="13" />服务状态</div>
        <div class="pt-stat-value is-text">
          <span class="dot" :class="`dot-${service.status}`" />
          <span>{{ serviceText }}</span>
        </div>
        <div class="pt-stat-foot" :class="{ 'is-error': service.status === 'down' }">{{ serviceSub }}</div>
      </div>

      <div class="pt-stat">
        <div class="pt-stat-label"><PtIcon name="shield" :size="13" />生效规则</div>
        <div class="pt-stat-value num-accent">{{ activeSummary ? activeSummary.activeCount : '—' }}</div>
        <div class="pt-stat-foot" :class="{ 'is-error': activeError }">
          <template v-if="activeError">加载失败 · 点击刷新重试</template>
          <template v-else>
            当前环境 · HTTP 与方法规则<template v-if="activeSummary?.notMineCount">，{{ activeSummary.notMineCount }} 条非本人</template>
          </template>
        </div>
      </div>

      <div class="pt-stat">
        <div class="pt-stat-label"><PtIcon name="target" :size="13" />探针在线</div>
        <div class="pt-stat-value">{{ onlineAgents }}</div>
        <div class="pt-stat-foot" :class="{ 'is-error': agentsError }">
          <template v-if="agentsError">状态加载失败</template>
          <template v-else>{{ environmentAgents.length }} 个已注册 · 当前环境</template>
        </div>
      </div>

      <div class="pt-stat">
        <div class="pt-stat-label"><PtIcon name="zap" :size="13" />近 1 小时命中 / 未命中</div>
        <div class="pt-stat-value">
          <span class="num-ok">{{ hourStats.matched }}</span>
          <span class="stat-slash">/</span>
          <span class="num-danger">{{ hourStats.unmatched }}</span>
        </div>
        <div class="pt-stat-foot">
          <template v-if="hitRate === null">近 1 小时暂无调用</template>
          <template v-else>命中率 {{ hitRate }}% · 共 {{ hourStats.total }} 次</template>
        </div>
      </div>
    </section>

    <div class="workbench-grid">
      <div class="main-col">
        <section class="panel trend-panel">
          <div class="panel-head">
            <div>
              <h2>调用趋势</h2>
              <p>
                {{ chartMode === '24h' ? '最近 24 小时 · 按小时聚合' : '最近 7 天 · 按天聚合' }}
                · 基于最近 {{ hourLogs.length }} 次调用
              </p>
            </div>
            <div class="chart-toggle" role="group" aria-label="趋势粒度">
              <button
                type="button"
                :class="{ 'is-active': chartMode === '24h' }"
                :aria-pressed="chartMode === '24h'"
                @click="setChartMode('24h')"
              >24 小时</button>
              <button
                type="button"
                :class="{ 'is-active': chartMode === '7d' }"
                :aria-pressed="chartMode === '7d'"
                @click="setChartMode('7d')"
              >7 天</button>
            </div>
          </div>

          <div class="chart-meta">
            <span class="chart-legend"><i class="legend-dot hit" />命中 {{ chartTotals.hit }}</span>
            <span class="chart-legend"><i class="legend-dot miss" />未命中 {{ chartTotals.miss }}</span>
            <span class="chart-peak-label">峰值 {{ chartPeak }} 次</span>
            <span class="chart-hint">悬停看读数 · 点击柱子锁定</span>
          </div>

          <div v-if="!chartTotals.total" class="chart-empty">
            <p>{{ loading ? '趋势加载中…' : '当前时段还没有 HTTP 调用' }}</p>
            <button v-if="!loading" type="button" class="chart-empty-link" @click="go('debug')">
              去调试 <PtIcon name="chev" :size="12" />
            </button>
          </div>

          <div
            v-else
            class="chart-plot"
            role="group"
            aria-label="调用趋势柱状图，每根柱子可聚焦查看该时段的调用、命中与未命中数"
          >
            <div class="chart-grid" aria-hidden="true">
              <span v-for="line in 4" :key="line" />
            </div>
            <div class="chart-cols" :class="[`is-${chartMode}`, { 'has-selection': Boolean(chartSelected) }]">
              <button
                v-for="(bucket, index) in chartBuckets"
                :key="bucket.key"
                type="button"
                class="chart-col"
                :class="{
                  'is-selected': chartSelected === bucket.key,
                  'is-hovered': chartHovered === bucket.key,
                  'is-first': index === 0,
                  'is-last': index === chartBuckets.length - 1
                }"
                :aria-label="chartAriaLabel(bucket)"
                :aria-pressed="chartSelected === bucket.key"
                @mouseenter="chartHovered = bucket.key"
                @mouseleave="chartHovered = ''"
                @focus="chartHovered = bucket.key"
                @blur="chartHovered = ''"
                @click="toggleChartBucket(bucket)"
              >
                <span class="chart-bar-area">
                  <span class="chart-bar-stack" :style="{ height: `${bucket.heightPct}%` }">
                    <span
                      v-if="activeChartKey === bucket.key"
                      class="chart-tip"
                      :class="{ 'is-locked': chartSelected === bucket.key }"
                      aria-hidden="true"
                    >
                      <span class="tip-time">{{ bucket.fullLabel }}</span>
                      <span class="tip-main"><b>{{ bucket.total }}</b> 次调用</span>
                      <span class="tip-split">
                        <span class="tip-hit">命中 {{ bucket.hit }}</span>
                        <span class="tip-miss">未命中 {{ bucket.miss }}</span>
                      </span>
                      <span v-if="bucket.rate !== null" class="tip-rate">命中率 {{ bucket.rate }}%</span>
                    </span>
                    <span class="chart-bar">
                      <span
                        v-if="bucket.miss"
                        class="chart-seg seg-miss"
                        :style="{ height: `${bucket.missPct}%`, bottom: `${bucket.hitPct}%` }"
                      />
                      <span
                        v-if="bucket.hit"
                        class="chart-seg seg-hit"
                        :style="{ height: `${bucket.hitPct}%` }"
                      />
                    </span>
                  </span>
                </span>
                <span class="chart-x">{{ bucket.axisLabel }}</span>
              </button>
            </div>
          </div>
        </section>

        <section class="panel progress-panel">
          <div class="panel-head">
            <div>
              <h2>关键进度</h2>
              <p>规则启用、请求命中与探针覆盖，点击一行进入对应页面</p>
            </div>
          </div>
          <div class="progress-list">
            <button
              v-for="row in progressRows"
              :key="row.key"
              type="button"
              class="progress-row"
              :class="{ 'is-empty': row.empty }"
              :data-progress="row.key"
              :aria-label="`${row.title}：${row.rate === null ? '暂无数据' : `${row.rate}%`}；${row.detail}`"
              @click="go(row.section)"
            >
              <span class="progress-icon" :class="`tone-${row.tone}`">
                <PtIcon :name="row.icon" :size="15" />
              </span>
              <span class="progress-main">
                <span class="progress-top">
                  <span class="progress-title">{{ row.title }}</span>
                  <span class="progress-value" :class="`tone-${row.tone}`">{{ row.rate === null ? '—' : `${row.rate}%` }}</span>
                </span>
                <span class="progress-track">
                  <span
                    class="progress-fill"
                    :class="`tone-${row.tone}`"
                    :style="{ width: `${row.rate ?? 0}%` }"
                  />
                </span>
                <span class="progress-detail">{{ row.detail }}</span>
              </span>
              <span class="progress-go">查看 <PtIcon name="chev" :size="12" /></span>
            </button>
          </div>
        </section>

        <section class="panel timeline-panel">
          <div class="panel-head">
            <div>
              <h2>最近调用</h2>
              <p>命中与未命中按时间倒序，点击行展开详情</p>
            </div>
            <el-button text type="primary" @click="go('logs')">查看全部日志</el-button>
          </div>

        <LoadingSkeleton v-if="loading" :rows="6" />
        <ErrorState
          v-else-if="loadError"
          title="最近调用加载失败"
          :message="loadError"
          @retry="reload"
        />
        <EmptyState
          v-else-if="!recentLogs.length"
          title="当前环境还没有 HTTP 调用"
          description="创建规则并发送一次请求后，这里会出现命中与未命中的时间线。"
          icon="inbox"
        >
          <template #actions>
            <el-button type="primary" :disabled="isProduction" @click="go('http-rules', { new: '1' })">新建规则</el-button>
            <el-button :disabled="isProduction" @click="go('http-rules', { import: '1' })">导入文档</el-button>
            <el-button :disabled="isProduction" @click="go('http-rules', { curl: '1' })">粘贴 curl</el-button>
            <el-button @click="go('debug')">去调试</el-button>
          </template>
        </EmptyState>

        <div v-else class="timeline">
          <article
            v-for="log in recentLogs"
            :key="log.id"
            class="tl-item"
            :class="{ miss: !log.matched, open: expandedId === log.id }"
          >
            <button
              type="button"
              class="tl-row"
              :aria-expanded="expandedId === log.id"
              @click="toggle(log)"
            >
              <span class="tl-time" :title="formatFullTime(log.createdAt)">{{ formatClock(log.createdAt) }}</span>
              <span class="dot" :class="log.matched ? 'dot-up' : 'dot-down'" />
              <span class="method mono">{{ methodOf(log) }}</span>
              <span class="tl-path">
                <span class="path-text mono">{{ pathOf(log) }}</span>
                <span class="tl-sub">{{ log.matched ? (log.ruleName || '已命中') : missText(log) }}</span>
              </span>
              <span class="code mono" :class="codeClass(log)">{{ statusCode(log) || '-' }}</span>
              <span class="duration mono">{{ log.durationMs ?? '-' }}<small>ms</small></span>
              <PtIcon name="chev" :size="13" class="chev" :class="{ 'is-open': expandedId === log.id }" />
            </button>

            <div v-if="expandedId === log.id" class="tl-detail">
              <div class="detail-grid">
                <div class="detail-cell">
                  <span class="k">Trace</span>
                  <span class="v mono">{{ log.traceId || '-' }}</span>
                </div>
                <div v-if="logBatchNo(log)" class="detail-cell">
                  <span class="k">批次</span>
                  <span class="v mono">{{ logBatchNo(log) }}</span>
                </div>
                <div class="detail-cell">
                  <span class="k">环境</span>
                  <span class="v">{{ log.environment || '-' }}</span>
                </div>
                <div class="detail-cell">
                  <span class="k">时间</span>
                  <span class="v">{{ formatFullTime(log.createdAt) }}</span>
                </div>
                <div class="detail-cell">
                  <span class="k">耗时</span>
                  <span class="v mono">{{ log.durationMs ?? '-' }} ms</span>
                </div>
                <div v-if="log.matched && log.ruleName" class="detail-cell">
                  <span class="k">命中规则</span>
                  <span class="v">{{ log.ruleName }}</span>
                </div>
              </div>

              <div class="detail-block">
                <div class="k">{{ log.matched ? '响应摘要' : '未命中原因' }}</div>
                <pre v-if="log.matched" class="code-block">{{ prettyResponse(log) }}</pre>
                <template v-else>
                  <p class="miss-note">{{ missText(log) }}</p>
                  <ul v-if="missReasons(log).length" class="miss-list">
                    <li v-for="(reason, index) in missReasons(log)" :key="index">{{ reason }}</li>
                  </ul>
                </template>
              </div>

              <div class="detail-actions">
                <el-button size="small" type="primary" @click="saveAsRule(log)">存为规则</el-button>
                <el-button size="small" @click="openDebug(log)">去调试</el-button>
                <PlatformJumpLinks :batch="logBatchNo(log)" :trace-id="log.traceId || ''" />
              </div>
            </div>
          </article>
        </div>
      </section>
      </div>

      <aside class="side-col">
        <section class="panel anchor-panel">
          <div class="anchor-head">
            <div class="anchor-eyebrow"><PtIcon name="target" :size="13" /> 当前环境</div>
            <h2 class="anchor-env">
              <template v-if="environment">{{ environment.name }} <span class="mono anchor-code">{{ environment.code }}</span></template>
              <template v-else>未选择环境</template>
            </h2>
            <p class="anchor-project">
              <template v-if="project">{{ project.name }} <span class="mono">{{ project.code }}</span></template>
              <template v-else>未选择项目</template>
            </p>
            <div class="anchor-chips">
              <span v-if="isProduction" class="anchor-chip is-danger">生产 · 禁止 Mock</span>
              <span v-else class="anchor-chip">{{ environment ? 'Mock 可用' : '等待选择环境' }}</span>
              <span v-if="isDemo" class="anchor-chip">示例项目</span>
            </div>
          </div>
          <div class="anchor-body">
            <div class="base-url">
              <div class="k">Mock 基地址</div>
              <div class="base-line">
                <code class="mono url-text">{{ mockBase || '选择项目后生成' }}</code>
                <el-button size="small" :disabled="!mockBase" @click="copyBaseUrl">复制</el-button>
              </div>
              <p class="hint">{{ environmentHint(store.currentEnvironmentCode) }}</p>
            </div>
            <div class="access-snippets">
              <div class="k">接入片段</div>
              <div class="access-actions">
                <el-button
                  size="small"
                  data-testid="overview-copy-url"
                  :disabled="!accessSnippets.url"
                  @click="copyAccessSnippet('url')"
                >复制 URL</el-button>
                <el-button
                  size="small"
                  data-testid="overview-copy-curl"
                  :disabled="!accessSnippets.curl"
                  @click="copyAccessSnippet('curl')"
                >复制 curl</el-button>
                <el-button
                  size="small"
                  data-testid="overview-copy-fetch"
                  :disabled="!accessSnippets.fetch"
                  @click="copyAccessSnippet('fetch')"
                >复制 fetch</el-button>
              </div>
              <p class="hint">
                示例路径 /api/example；curl 与 fetch 自动带上当前环境的
                <code class="mono">X-Mock-Env</code>。
              </p>
            </div>
          </div>
        </section>

        <section class="panel quick-panel">
          <div class="panel-head compact">
            <div>
              <h2>快捷操作</h2>
              <p>常用入口直接开始</p>
            </div>
          </div>
          <div class="quick-actions">
            <button
              type="button"
              class="quick primary"
              :disabled="isProduction"
              :aria-disabled="isProduction"
              @click="go('http-rules', { new: '1' })"
            >
              <span class="quick-copy">
                <span class="quick-title">新建规则</span>
                <span class="quick-desc">在当前环境创建 HTTP Mock</span>
              </span>
              <PtIcon name="chev" :size="14" class="quick-arrow" />
            </button>
            <button type="button" class="quick" @click="go('debug')">
              <span class="quick-copy">
                <span class="quick-title">打开调试</span>
                <span class="quick-desc">发送请求并查看命中过程</span>
              </span>
              <PtIcon name="chev" :size="14" class="quick-arrow" />
            </button>
            <button type="button" class="quick" @click="go('logs')">
              <span class="quick-copy">
                <span class="quick-title">查看日志</span>
                <span class="quick-desc">按命中、环境、trace 检索</span>
              </span>
              <PtIcon name="chev" :size="14" class="quick-arrow" />
            </button>
          </div>
        </section>

        <section class="panel next-panel">
          <div class="panel-head compact">
            <div>
              <h2>下一步</h2>
              <p>接入前端或探针，或在变更后核对生效</p>
            </div>
          </div>
          <div class="next-links">
            <button type="button" class="next-link" data-testid="overview-next-frontend-onboard" @click="go('frontend-onboard')">
              <span class="next-icon"><PtIcon name="link" :size="14" /></span>
              <span class="next-copy">
                <span class="next-title">前端接入</span>
                <span class="next-desc">按当前项目/环境生成 mock.config.json 与 Vite 片段</span>
              </span>
              <PtIcon name="chev" :size="13" class="next-arrow" />
            </button>
            <button type="button" class="next-link" @click="go('agent')">
              <span class="next-icon"><PtIcon name="terminal" :size="14" /></span>
              <span class="next-copy">
                <span class="next-title">接入探针</span>
                <span class="next-desc">方法 Mock 需要在线探针才能生效</span>
              </span>
              <PtIcon name="chev" :size="13" class="next-arrow" />
            </button>
            <button type="button" class="next-link" @click="go('active-rules')">
              <span class="next-icon"><PtIcon name="shield" :size="14" /></span>
              <span class="next-copy">
                <span class="next-title">核对生效规则</span>
                <span class="next-desc">按环境查看启用、到期与归属</span>
              </span>
              <PtIcon name="chev" :size="13" class="next-arrow" />
            </button>
            <button type="button" class="next-link" @click="go('activity')">
              <span class="next-icon"><PtIcon name="activity" :size="14" /></span>
              <span class="next-copy">
                <span class="next-title">查看变更记录</span>
                <span class="next-desc">谁在什么时候改了哪条规则</span>
              </span>
              <PtIcon name="chev" :size="13" class="next-arrow" />
            </button>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.workbench {
  padding-bottom: var(--pt-space-7);
}

.onboarding {
  margin-bottom: var(--pt-space-4);
  padding: var(--pt-space-4);
  border: 1px solid var(--pt-accent-line);
  border-radius: var(--pt-r-panel);
  background:
    var(--pt-glow),
    linear-gradient(180deg, var(--pt-accent-soft), transparent 70%),
    var(--pt-panel);
  box-shadow: var(--pt-shadow-card);
}

.onboarding-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
}

.onboarding-kicker {
  display: inline-block;
  margin-bottom: 2px;
  color: var(--pt-accent-text);
  font-size: var(--pt-font-xs);
  font-weight: var(--pt-weight-semibold);
  letter-spacing: 0.04em;
}

.onboarding-head h2 {
  margin: 0;
  font-size: var(--pt-font-md);
  line-height: var(--pt-lh-md);
  color: var(--pt-text);
}

.onboarding-head p {
  margin: 2px 0 0;
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.onboarding-steps {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: var(--pt-space-3);
}

.onboarding-step {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  min-width: 0;
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  color: var(--pt-text);
  text-align: left;
  cursor: pointer;
  transition: border-color var(--pt-dur-fast) var(--pt-ease-out),
    background-color var(--pt-dur-fast) var(--pt-ease-out);
}

.onboarding-step:hover {
  border-color: var(--pt-accent-line);
  background: var(--pt-row-hover);
}

.onboarding-step:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: 2px;
}

.onboarding-index {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 24px;
  height: 24px;
  border-radius: 50%;
  background: var(--pt-accent);
  color: var(--pt-white);
  font-size: var(--pt-font-sm);
  font-weight: var(--pt-weight-semibold);
}

.onboarding-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.onboarding-copy b {
  font-size: var(--pt-font-base);
  font-weight: var(--pt-weight-medium);
}

.onboarding-copy small {
  overflow: hidden;
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.onboarding-arrow {
  flex: none;
  margin-left: auto;
  color: var(--pt-faint);
}

@media (max-width: 900px) {
  .onboarding-steps {
    grid-template-columns: minmax(0, 1fr);
  }
}

.stat-slash {
  margin: 0 3px;
  color: var(--pt-line);
  font-weight: 400;
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
  display: inline-block;
  background: var(--pt-text-disabled);
}

.dot-up {
  background: var(--pt-ok);
}

.dot-down {
  background: var(--pt-danger);
}

.dot-loading {
  background: var(--pt-warn);
}

.workbench-grid {
  display: grid;
  grid-template-columns: minmax(0, 2.05fr) minmax(300px, 1fr);
  gap: var(--pt-space-4);
  margin-top: var(--pt-space-4);
  align-items: start;
}

.main-col {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-4);
  min-width: 0;
}

.panel {
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel);
  padding: var(--pt-space-4);
}

.side-col {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-4);
}

/* ---------- Trend chart ---------- */

.chart-toggle {
  display: inline-flex;
  flex: none;
  gap: 2px;
  padding: 2px;
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-pill);
  background: var(--pt-panel-2);
}

.chart-toggle button {
  padding: 4px 10px;
  border: 0;
  border-radius: var(--pt-r-pill);
  background: transparent;
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  cursor: pointer;
}

.chart-toggle button:hover {
  color: var(--pt-text);
}

.chart-toggle button.is-active {
  background: var(--pt-panel);
  color: var(--pt-accent-text);
  font-weight: var(--pt-weight-semibold);
  box-shadow: var(--pt-shadow-card);
}

.chart-toggle button:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: 1px;
}

.chart-meta {
  display: flex;
  align-items: center;
  gap: var(--pt-space-4);
  flex-wrap: wrap;
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.chart-legend {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.legend-dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 2px;
}

.legend-dot.hit {
  background: var(--pt-chart-hit);
}

.legend-dot.miss {
  background: var(--pt-danger);
}

.chart-peak-label {
  color: var(--pt-faint);
  font-variant-numeric: tabular-nums;
}

.chart-hint {
  margin-left: auto;
  color: var(--pt-faint);
}

.chart-plot {
  position: relative;
  height: 236px;
  margin-top: var(--pt-space-2);
}

.chart-grid {
  position: absolute;
  inset: 0 0 20px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  pointer-events: none;
}

.chart-grid span {
  height: 0;
  border-top: 1px dashed var(--pt-chart-grid);
}

.chart-cols {
  position: absolute;
  inset: 0;
  display: grid;
  grid-template-columns: repeat(24, minmax(0, 1fr));
  gap: 2px;
}

.chart-cols.is-7d {
  grid-template-columns: repeat(7, minmax(0, 1fr));
  gap: var(--pt-space-2);
}

.chart-col {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: stretch;
  min-width: 0;
  padding: 0;
  border: 0;
  border-radius: var(--pt-r-sm);
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
}

.chart-col:hover {
  background: var(--pt-chart-col-hover);
}

.chart-col:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: 2px;
}

.chart-bar-area {
  flex: 1;
  min-height: 0;
  display: flex;
  align-items: flex-end;
  justify-content: center;
  padding-top: 96px;
}

.chart-bar-stack {
  position: relative;
  display: block;
  width: min(70%, 42px);
  min-width: 8px;
  transition: height var(--pt-dur-base) var(--pt-ease-out);
}

.chart-cols.is-24h .chart-bar-stack {
  width: min(74%, 18px);
}

.chart-bar {
  position: relative;
  display: block;
  width: 100%;
  height: 100%;
  border-radius: 4px 4px 2px 2px;
  background: var(--pt-panel-3);
  overflow: hidden;
}

.chart-seg {
  position: absolute;
  left: 0;
  right: 0;
  display: block;
}

.seg-hit {
  bottom: 0;
  background: var(--pt-chart-hit);
}

.seg-miss {
  background: var(--pt-chart-miss);
}

.chart-col.is-hovered .chart-bar {
  filter: brightness(1.08);
}

.chart-col.is-selected .seg-hit {
  background: var(--pt-chart-hit-selected);
}

.chart-col.is-selected .seg-miss {
  background: var(--pt-chart-miss-selected);
}

.chart-col.is-selected .chart-bar {
  outline: 2px solid var(--pt-accent);
  outline-offset: 2px;
  box-shadow: 0 0 0 4px var(--pt-accent-soft);
}

.chart-cols.has-selection .chart-col:not(.is-selected) .chart-bar {
  opacity: 0.82;
}

.chart-x {
  display: flex;
  align-items: flex-end;
  justify-content: center;
  height: 20px;
  color: var(--pt-faint);
  font-size: 9.5px;
  letter-spacing: 0.01em;
  white-space: nowrap;
  overflow: visible;
}

.chart-col.is-first .chart-x {
  justify-content: flex-start;
}

.chart-col.is-last .chart-x {
  justify-content: flex-end;
}

.chart-tip {
  position: absolute;
  left: 50%;
  bottom: calc(100% + 8px);
  z-index: 3;
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 118px;
  padding: 7px 9px;
  border: 1px solid var(--pt-chart-readout-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-chart-readout-bg);
  color: var(--pt-chart-readout-text);
  box-shadow: var(--pt-chart-readout-shadow);
  font-size: 11px;
  line-height: 15px;
  white-space: nowrap;
  pointer-events: none;
  transform: translateX(-50%);
}

.chart-tip.is-locked {
  border-color: var(--pt-accent);
  box-shadow: var(--pt-chart-readout-shadow), 0 0 0 1px var(--pt-accent-line);
}

.chart-col.is-first .chart-tip {
  left: 0;
  transform: none;
}

.chart-col.is-last .chart-tip {
  right: 0;
  left: auto;
  transform: none;
}

.tip-time {
  color: var(--pt-chart-readout-muted);
  font-size: 10px;
  letter-spacing: 0.02em;
}

.tip-main {
  font-size: 12px;
}

.tip-main b {
  font-size: 14px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.tip-split {
  display: flex;
  gap: 8px;
  color: var(--pt-chart-readout-muted);
  font-variant-numeric: tabular-nums;
}

.tip-hit {
  color: var(--pt-ok-text);
}

.tip-miss {
  color: var(--pt-p0-text);
}

.chart-tip .tip-hit {
  color: var(--pt-chart-readout-hit);
}

.chart-tip .tip-miss {
  color: var(--pt-chart-readout-miss);
}

.tip-rate {
  color: var(--pt-chart-readout-muted);
  font-size: 10px;
}

.chart-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: var(--pt-space-2);
  height: 180px;
  margin-top: var(--pt-space-2);
  border: 1px dashed var(--pt-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
  color: var(--pt-faint);
  font-size: var(--pt-font-sm);
}

.chart-empty-link {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 2px 6px;
  border: 0;
  border-radius: var(--pt-r-xs);
  background: transparent;
  color: var(--pt-accent-text);
  font-size: var(--pt-font-xs);
  cursor: pointer;
}

.chart-empty-link:hover {
  background: var(--pt-accent-soft);
}

/* ---------- Progress ---------- */

.progress-list {
  display: flex;
  flex-direction: column;
}

.progress-row {
  display: flex;
  align-items: flex-start;
  gap: var(--pt-space-3);
  width: 100%;
  padding: 12px var(--pt-space-2);
  border: 0;
  border-top: 1px solid var(--pt-line-soft);
  border-radius: 0;
  background: transparent;
  color: inherit;
  text-align: left;
  font: inherit;
  cursor: pointer;
}

.progress-row:first-child {
  border-top: 0;
}

.progress-row:hover {
  background: var(--pt-row-hover);
}

.progress-row:focus-visible {
  outline: 2px solid var(--pt-focus);
  outline-offset: -2px;
}

.progress-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex: none;
  width: 30px;
  height: 30px;
  border-radius: var(--pt-r-sm);
  background: var(--pt-accent-soft);
  color: var(--pt-accent-text);
}

.progress-icon.tone-ok {
  background: var(--pt-ok-soft);
  color: var(--pt-ok-text);
}

.progress-icon.tone-purple {
  background: var(--pt-purple-soft);
  color: var(--pt-purple-text);
}

.progress-main {
  display: flex;
  flex-direction: column;
  gap: 5px;
  flex: 1;
  min-width: 0;
}

.progress-top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--pt-space-2);
}

.progress-title {
  font-size: var(--pt-font-base);
  font-weight: var(--pt-weight-medium);
  color: var(--pt-text);
}

.progress-value {
  color: var(--pt-accent-text);
  font-size: var(--pt-font-md);
  font-weight: var(--pt-weight-semibold);
  font-variant-numeric: tabular-nums;
}

.progress-value.tone-ok {
  color: var(--pt-ok-text);
}

.progress-value.tone-purple {
  color: var(--pt-purple-text);
}

.progress-track {
  height: 6px;
  border-radius: var(--pt-r-pill);
  background: var(--pt-track);
  overflow: hidden;
}

.progress-fill {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: var(--pt-accent);
  transition: width var(--pt-dur-slow) var(--pt-ease-out);
}

.progress-fill.tone-ok {
  background: var(--pt-ok);
}

.progress-fill.tone-purple {
  background: var(--pt-purple);
}

.progress-detail {
  color: var(--pt-faint);
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
}

.progress-go {
  align-self: center;
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex: none;
  color: var(--pt-accent-text);
  font-size: var(--pt-font-xs);
  opacity: 0;
  transform: translateX(-3px);
  transition:
    opacity var(--pt-dur-fast) var(--pt-ease-out),
    transform var(--pt-dur-fast) var(--pt-ease-out);
}

.progress-row:hover .progress-go,
.progress-row:focus-visible .progress-go {
  opacity: 1;
  transform: none;
}

.progress-row.is-empty .progress-value {
  color: var(--pt-faint);
}

/* ---------- Gradient anchor ---------- */

.anchor-panel {
  padding: 0;
  overflow: hidden;
  box-shadow: 0 10px 26px var(--pt-anchor-glow);
}

.anchor-head {
  position: relative;
  padding: var(--pt-space-4);
  background: var(--pt-anchor-grad);
  color: var(--pt-anchor-text);
}

.anchor-head::after {
  content: '';
  position: absolute;
  inset: 0;
  background: radial-gradient(140px 80px at 92% 0%, var(--pt-anchor-sheen), transparent 70%);
  pointer-events: none;
}

.anchor-eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  color: var(--pt-anchor-muted);
  font-size: var(--pt-font-xs);
  letter-spacing: 0.04em;
}

.anchor-env {
  position: relative;
  margin: 6px 0 0;
  font-size: var(--pt-font-lg);
  line-height: var(--pt-lh-lg);
  font-weight: 650;
  letter-spacing: -0.01em;
}

.anchor-code {
  padding: 1px 6px;
  border: 1px solid var(--pt-anchor-chip-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-anchor-chip-bg);
  font-size: 10.5px;
  font-weight: var(--pt-weight-medium);
  vertical-align: middle;
}

.anchor-project {
  margin: 4px 0 0;
  color: var(--pt-anchor-muted);
  font-size: var(--pt-font-sm);
}

.anchor-chips {
  position: relative;
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}

.anchor-chip {
  padding: 2px 8px;
  border: 1px solid var(--pt-anchor-chip-line);
  border-radius: var(--pt-r-pill);
  background: var(--pt-anchor-chip-bg);
  color: var(--pt-anchor-text);
  font-size: 10.5px;
  line-height: 15px;
}

.anchor-chip.is-danger {
  background: var(--pt-scrim-soft);
  border-color: var(--pt-anchor-chip-line);
}

.anchor-body {
  padding: var(--pt-space-3) var(--pt-space-4) var(--pt-space-4);
}

.anchor-body .base-url {
  margin-top: 0;
  padding-top: 0;
  border-top: 0;
}

.panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
}

.panel-head.compact {
  margin-bottom: var(--pt-space-3);
}

.panel-head h2 {
  margin: 0;
  font-size: var(--pt-font-md);
  line-height: var(--pt-lh-md);
  font-weight: 600;
  color: var(--pt-text);
}

.panel-head p {
  margin: 2px 0 0;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.timeline {
  border-top: 1px solid var(--pt-line-soft);
}

.tl-item {
  border-bottom: 1px solid var(--pt-line-soft);
}

.tl-item:last-child {
  border-bottom: none;
}

.tl-row {
  width: 100%;
  display: grid;
  grid-template-columns: 64px 8px 52px minmax(0, 1fr) 56px 64px 16px;
  align-items: center;
  gap: var(--pt-space-3);
  padding: 10px var(--pt-space-1);
  background: none;
  border: none;
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
}

.tl-row:hover {
  background: var(--pt-row-hover);
}

.tl-item.open .tl-row {
  background: var(--pt-accent-soft);
}

.tl-time {
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.method {
  font-size: var(--pt-font-xs);
  font-weight: 600;
  color: var(--pt-muted);
}

.tl-path {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.path-text {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-sm);
  color: var(--pt-text);
}

.tl-item.miss .path-text {
  color: var(--pt-danger);
}

.tl-sub {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-xs);
  line-height: 16px;
  color: var(--pt-faint);
}

.tl-item.miss .tl-sub {
  color: var(--pt-danger);
}

.code {
  font-size: var(--pt-font-xs);
  font-weight: 600;
  text-align: right;
}

.code-success {
  color: var(--pt-ok);
}

.code-warning {
  color: var(--pt-warn);
}

.code-danger {
  color: var(--pt-danger);
}

.code-none {
  color: var(--pt-faint);
}

.duration {
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
  text-align: right;
}

.duration small {
  margin-left: 2px;
  font-size: 10px;
  color: var(--pt-faint);
}

.chev {
  color: var(--pt-faint);
  justify-self: end;
  transition:
    transform var(--pt-dur-base) var(--pt-ease-out),
    color var(--pt-dur-fast) var(--pt-ease-out);
}

.tl-item.open .chev {
  transform: rotate(90deg);
  color: var(--pt-accent-text);
}

.tl-item.miss {
  box-shadow: inset 2px 0 var(--pt-p0);
}

.tl-item.miss .tl-sub {
  color: var(--pt-muted);
}

.tl-detail {
  padding: var(--pt-space-3) var(--pt-space-4) var(--pt-space-4);
  background: var(--pt-bg);
  border-top: 1px solid var(--pt-line-soft);
}

.detail-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: var(--pt-space-2) var(--pt-space-4);
  margin-bottom: var(--pt-space-3);
}

.detail-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.detail-cell .v {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-sm);
}

.k {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-faint);
}

.code-block {
  margin: var(--pt-space-1) 0 0;
  padding: var(--pt-space-3);
  background: var(--pt-code-bg);
  color: var(--pt-code-text);
  border-radius: var(--pt-r-md);
  font-family: var(--pt-mono);
  font-size: var(--pt-font-xs);
  line-height: 18px;
  overflow: auto;
  max-height: 220px;
  white-space: pre-wrap;
  word-break: break-word;
}

.miss-note {
  margin: var(--pt-space-1) 0 0;
  font-size: var(--pt-font-sm);
  color: var(--pt-danger);
}

.miss-list {
  margin: var(--pt-space-2) 0 0;
  padding-left: 18px;
  font-size: var(--pt-font-xs);
  line-height: 20px;
  color: var(--pt-muted);
}

.detail-actions {
  display: flex;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-3);
}

.quick-actions {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
}

.quick {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  width: 100%;
  padding: 10px var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
}

.quick:hover {
  background: var(--pt-row-hover);
}

.quick:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.quick:disabled:hover {
  background: var(--pt-panel);
}

.quick.primary:hover {
  border-color: var(--pt-accent);
}

.quick-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.quick-title {
  font-size: var(--pt-font-base);
  font-weight: 600;
}

.quick-desc {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.next-links {
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
}

.next-link {
  display: flex;
  align-items: center;
  gap: var(--pt-space-3);
  width: 100%;
  padding: 10px var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel);
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
}

.next-link:hover {
  background: var(--pt-row-hover);
  border-color: var(--pt-line);
}

.next-link:hover .next-arrow {
  color: var(--pt-accent);
  transform: translateX(2px);
}

.next-icon {
  display: grid;
  place-items: center;
  flex: none;
  width: 26px;
  height: 26px;
  border-radius: var(--pt-r-sm);
  background: var(--pt-accent-soft);
  color: var(--pt-accent);
}

.next-copy {
  display: flex;
  flex-direction: column;
  gap: 1px;
  min-width: 0;
}

.next-title {
  font-size: var(--pt-font-sm);
  font-weight: 600;
}

.next-desc {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.next-arrow {
  flex: none;
  margin-left: auto;
  color: var(--pt-faint);
  transition:
    transform var(--pt-dur-base) var(--pt-ease-out),
    color var(--pt-dur-fast) var(--pt-ease-out);
}

@media (max-width: 1100px) {
  .workbench-grid {
    grid-template-columns: minmax(0, 1fr);
  }

  /* Let the gradient anchor sit right after the trend + progress, instead of
     dropping below the long timeline on single-column layouts. */
  .main-col,
  .side-col {
    display: contents;
  }

  .trend-panel { order: 1; }
  .progress-panel { order: 2; }
  .anchor-panel { order: 3; }
  .timeline-panel { order: 4; }
  .quick-panel { order: 5; }
  .next-panel { order: 6; }
}

@media (max-width: 760px) {
  .chart-meta {
    gap: var(--pt-space-3);
  }

  .chart-hint {
    display: none;
  }

  .chart-tip {
    min-width: 104px;
  }
}

@media (hover: none) {
  .progress-go {
    opacity: 1;
    transform: none;
  }
}

@media (prefers-reduced-motion: reduce) {
  .chart-bar,
  .progress-fill,
  .progress-go,
  .chev {
    transition: none;
  }
}

@media (max-width: 720px) {
  .tl-row {
    grid-template-columns: 56px 8px 44px minmax(0, 1fr) 40px 16px;
    gap: var(--pt-space-2);
  }
  .duration {
    display: none;
  }
}

@media (max-width: 520px) {
  .tl-row {
    grid-template-columns: 52px 8px 40px minmax(0, 1fr) 16px;
  }
  .code {
    display: none;
  }
}

.quick-arrow {
  color: var(--pt-faint);
  flex: none;
}

.quick.primary {
  background: var(--pt-accent-soft);
  border-color: var(--pt-accent-line);
}

.quick.primary .quick-title {
  color: var(--pt-accent-text);
}

.env-list {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: var(--pt-space-2);
}

.env-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--pt-space-3);
}

.env-row dt {
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.env-row dd {
  margin: 0;
  min-width: 0;
  text-align: right;
  font-size: var(--pt-font-sm);
  color: var(--pt-text);
}

.base-url {
  margin-top: var(--pt-space-3);
  padding-top: var(--pt-space-3);
  border-top: 1px dashed var(--pt-line-soft);
}

.base-line {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  margin-top: var(--pt-space-1);
}

.url-text {
  flex: 1;
  min-width: 0;
  padding: 4px 8px;
  background: var(--pt-row-hover);
  border-radius: var(--pt-r-sm);
  font-size: var(--pt-font-xs);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hint {
  margin: var(--pt-space-2) 0 0;
  font-size: var(--pt-font-xs);
  color: var(--pt-faint);
}

.access-snippets {
  margin-top: var(--pt-space-3);
  padding-top: var(--pt-space-3);
  border-top: 1px dashed var(--pt-line-soft);
}

.access-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: var(--pt-space-1);
}

.access-actions .el-button + .el-button {
  margin-left: 0;
}

.muted {
  color: var(--pt-faint);
}

.mono {
  font-family: var(--pt-mono);
}
</style>
