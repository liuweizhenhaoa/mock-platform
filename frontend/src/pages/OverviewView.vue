<script setup>
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useProjectStore } from '../store/project'
import { getHealth } from '../api/system'
import { listAgents } from '../api/projects'
import { getActiveRules } from '../api/collaboration'
import { listLogs } from '../api/logs'
import { describeApiError } from '../api/client'
import { mockBaseUrl, environmentHint } from '../utils/endpoint'
import PageHeader from '../components/ui/PageHeader.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import ProductionMockAlert from '../components/ui/ProductionMockAlert.vue'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const service = ref({ status: 'loading', service: '', projects: null, detail: '' })
const activeSummary = ref(null)
const activeError = ref('')
const agents = ref([])
const agentsError = ref('')
const recentLogs = ref([])
const hourLogs = ref([])
const loading = ref(false)
const loadError = ref('')
const expandedId = ref(null)

const project = computed(() => store.currentProject)
const environment = computed(() => store.currentEnvironment)
const environmentCode = computed(() => store.currentEnvironmentCode)
const isProduction = computed(() => store.isProduction)
const isDemo = computed(() => project.value?.code === 'DEMO')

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

const mockBase = computed(() => mockBaseUrl(project.value?.code))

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
  const environment = environmentCode.value || undefined
  const [activeResult, agentsResult, recentResult, hourResult] = await Promise.allSettled([
    getActiveRules(store.currentId, environment),
    listAgents(store.currentId),
    listLogs(store.currentId, { environment, type: 'HTTP', page: 0, size: 20 }),
    listLogs(store.currentId, { environment, type: 'HTTP', page: 0, size: 100 })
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
  return new Date(value).toLocaleTimeString('zh-CN', { hour12: false })
}

function formatFullTime(value) {
  return value ? new Date(value).toLocaleString() : '-'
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

const MISS_LABELS = {
  ENV_NOT_FOUND: '环境编码不存在或当前账号无权访问',
  NO_RULE_MATCHED: '当前环境下没有规则匹配该请求',
  RULE_DISABLED: '匹配到的规则已停用',
  EXPIRED: '匹配到的规则已过期'
}

function missText(log) {
  if (log.missReason && MISS_LABELS[log.missReason]) return MISS_LABELS[log.missReason]
  if (log.missReason) return log.missReason
  return '未命中任何生效规则'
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
</script>

<template>
  <div class="page workbench">
    <PageHeader title="运行工作台" subtitle="当前环境的服务状态、最近调用与快捷入口">
      <template #actions>
        <el-tag v-if="isDemo" type="warning" effect="plain">示例项目</el-tag>
        <el-button :loading="loading" @click="reload">刷新</el-button>
      </template>
    </PageHeader>

    <ProductionMockAlert :environment="environment" />

    <section class="metric-strip" aria-label="当前环境关键指标">
      <div class="metric">
        <div class="metric-label">服务状态</div>
        <div class="metric-value">
          <span class="dot" :class="`dot-${service.status}`" />
          <span>{{ serviceText }}</span>
        </div>
        <div class="metric-sub" :class="{ 'sub-error': service.status === 'down' }">{{ serviceSub }}</div>
      </div>

      <div class="metric">
        <div class="metric-label">生效规则</div>
        <div class="metric-value">
          <span class="metric-number">{{ activeSummary ? activeSummary.activeCount : '—' }}</span>
        </div>
        <div class="metric-sub" :class="{ 'sub-error': activeError }">
          <template v-if="activeError">加载失败 · 点击刷新重试</template>
          <template v-else>
            当前环境 · HTTP 与方法规则<template v-if="activeSummary?.notMineCount">，{{ activeSummary.notMineCount }} 条非本人</template>
          </template>
        </div>
      </div>

      <div class="metric">
        <div class="metric-label">探针在线</div>
        <div class="metric-value">
          <span class="metric-number">{{ onlineAgents }}</span>
        </div>
        <div class="metric-sub" :class="{ 'sub-error': agentsError }">
          <template v-if="agentsError">状态加载失败</template>
          <template v-else>{{ environmentAgents.length }} 个已注册 · 当前环境</template>
        </div>
      </div>

      <div class="metric">
        <div class="metric-label">近 1 小时命中 / 未命中</div>
        <div class="metric-value">
          <span class="metric-number value-success">{{ hourStats.matched }}</span>
          <span class="metric-divider">/</span>
          <span class="metric-number value-danger">{{ hourStats.unmatched }}</span>
        </div>
        <div class="metric-sub">
          <template v-if="hitRate === null">近 1 小时暂无调用</template>
          <template v-else>命中率 {{ hitRate }}% · 共 {{ hourStats.total }} 次</template>
        </div>
      </div>
    </section>

    <div class="workbench-grid">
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
        >
          <template #actions>
            <el-button type="primary" :disabled="isProduction" @click="go('http-rules', { new: '1' })">新建规则</el-button>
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
              <span class="chev">{{ expandedId === log.id ? '▾' : '▸' }}</span>
            </button>

            <div v-if="expandedId === log.id" class="tl-detail">
              <div class="detail-grid">
                <div class="detail-cell">
                  <span class="k">Trace</span>
                  <span class="v mono">{{ log.traceId || '-' }}</span>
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
              </div>
            </div>
          </article>
        </div>
      </section>

      <aside class="side-col">
        <section class="panel">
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
              <span class="quick-arrow">›</span>
            </button>
            <button type="button" class="quick" @click="go('debug')">
              <span class="quick-copy">
                <span class="quick-title">打开调试</span>
                <span class="quick-desc">发送请求并查看命中过程</span>
              </span>
              <span class="quick-arrow">›</span>
            </button>
            <button type="button" class="quick" @click="go('logs')">
              <span class="quick-copy">
                <span class="quick-title">查看日志</span>
                <span class="quick-desc">按命中、环境、trace 检索</span>
              </span>
              <span class="quick-arrow">›</span>
            </button>
          </div>
        </section>

        <section class="panel">
          <div class="panel-head compact">
            <div>
              <h2>当前环境</h2>
              <p>调用地址与作用域</p>
            </div>
          </div>
          <dl class="env-list">
            <div class="env-row">
              <dt>项目</dt>
              <dd>
                <template v-if="project">{{ project.name }} <span class="muted mono">{{ project.code }}</span></template>
                <template v-else>未选择项目</template>
              </dd>
            </div>
            <div class="env-row">
              <dt>环境</dt>
              <dd>
                <template v-if="environment">{{ environment.name }} <span class="muted mono">{{ environment.code }}</span>
                  <el-tag v-if="isProduction" size="small" type="danger" effect="plain" style="margin-left: 6px">生产 · 禁止 Mock</el-tag>
                </template>
                <template v-else>未选择环境</template>
              </dd>
            </div>
          </dl>
          <div class="base-url">
            <div class="k">Mock 基地址</div>
            <div class="base-line">
              <code class="mono url-text">{{ mockBase || '选择项目后生成' }}</code>
              <el-button size="small" :disabled="!mockBase" @click="copyBaseUrl">复制</el-button>
            </div>
            <p class="hint">{{ environmentHint(store.currentEnvironmentCode) }}</p>
          </div>
        </section>
      </aside>
    </div>
  </div>
</template>

<style scoped>
.workbench {
  padding-bottom: var(--mp-space-7);
}

.metric-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  background: var(--mp-surface);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius-lg);
  overflow: hidden;
}

.metric {
  min-width: 0;
  padding: var(--mp-space-4) var(--mp-space-5);
  border-left: 1px solid var(--mp-border-light);
}

.metric:first-child {
  border-left: none;
}

.metric-label {
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-secondary);
}

.metric-value {
  display: flex;
  align-items: baseline;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-2);
  font-size: var(--mp-font-lg);
  line-height: var(--mp-line-lg);
  font-weight: 600;
  color: var(--mp-text);
}

.metric-number {
  font-family: var(--mp-font-mono);
  font-size: 26px;
  line-height: 30px;
}

.metric-divider {
  color: var(--mp-text-disabled);
  font-weight: 400;
}

.value-success {
  color: var(--mp-success);
}

.value-danger {
  color: var(--mp-danger);
}

.metric-sub {
  margin-top: var(--mp-space-1);
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.metric-sub.sub-error {
  color: var(--mp-danger);
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  flex: none;
  display: inline-block;
  background: var(--mp-text-disabled);
}

.dot-up {
  background: var(--mp-success);
}

.dot-down {
  background: var(--mp-danger);
}

.dot-loading {
  background: var(--mp-warning);
}

.workbench-grid {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(280px, 1fr);
  gap: var(--mp-space-4);
  margin-top: var(--mp-space-4);
  align-items: start;
}

.panel {
  background: var(--mp-surface);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius-lg);
  padding: var(--mp-space-4);
}

.side-col {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-4);
}

.panel-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--mp-space-3);
  margin-bottom: var(--mp-space-3);
}

.panel-head.compact {
  margin-bottom: var(--mp-space-3);
}

.panel-head h2 {
  margin: 0;
  font-size: var(--mp-font-md);
  line-height: var(--mp-line-md);
  font-weight: 600;
  color: var(--mp-text);
}

.panel-head p {
  margin: 2px 0 0;
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.timeline {
  border-top: 1px solid var(--mp-border-light);
}

.tl-item {
  border-bottom: 1px solid var(--mp-border-light);
}

.tl-item:last-child {
  border-bottom: none;
}

.tl-row {
  width: 100%;
  display: grid;
  grid-template-columns: 64px 8px 52px minmax(0, 1fr) 56px 64px 16px;
  align-items: center;
  gap: var(--mp-space-3);
  padding: 10px var(--mp-space-1);
  background: none;
  border: none;
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
}

.tl-row:hover {
  background: var(--mp-surface-hover);
}

.tl-item.open .tl-row {
  background: var(--mp-surface-selected);
}

.tl-time {
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
}

.method {
  font-size: var(--mp-font-xs);
  font-weight: 600;
  color: var(--mp-text-secondary);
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
  font-size: var(--mp-font-sm);
  color: var(--mp-text);
}

.tl-item.miss .path-text {
  color: var(--mp-danger);
}

.tl-sub {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--mp-font-xs);
  line-height: 16px;
  color: var(--mp-text-tertiary);
}

.tl-item.miss .tl-sub {
  color: var(--mp-danger);
}

.code {
  font-size: var(--mp-font-xs);
  font-weight: 600;
  text-align: right;
}

.code-success {
  color: var(--mp-success);
}

.code-warning {
  color: var(--mp-warning);
}

.code-danger {
  color: var(--mp-danger);
}

.code-none {
  color: var(--mp-text-tertiary);
}

.duration {
  font-size: var(--mp-font-xs);
  color: var(--mp-text-secondary);
  text-align: right;
}

.duration small {
  margin-left: 2px;
  font-size: 10px;
  color: var(--mp-text-tertiary);
}

.chev {
  color: var(--mp-text-tertiary);
  font-size: var(--mp-font-sm);
  text-align: right;
}

.tl-detail {
  padding: var(--mp-space-3) var(--mp-space-4) var(--mp-space-4);
  background: var(--mp-bg-page);
  border-top: 1px solid var(--mp-border-light);
}

.detail-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: var(--mp-space-2) var(--mp-space-4);
  margin-bottom: var(--mp-space-3);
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
  font-size: var(--mp-font-sm);
}

.k {
  font-size: var(--mp-font-xs);
  line-height: var(--mp-line-xs);
  color: var(--mp-text-tertiary);
}

.code-block {
  margin: var(--mp-space-1) 0 0;
  padding: var(--mp-space-3);
  background: var(--mp-code-bg);
  color: var(--mp-code-text);
  border-radius: var(--mp-radius);
  font-family: var(--mp-font-mono);
  font-size: var(--mp-font-xs);
  line-height: 18px;
  overflow: auto;
  max-height: 220px;
  white-space: pre-wrap;
  word-break: break-word;
}

.miss-note {
  margin: var(--mp-space-1) 0 0;
  font-size: var(--mp-font-sm);
  color: var(--mp-danger);
}

.miss-list {
  margin: var(--mp-space-2) 0 0;
  padding-left: 18px;
  font-size: var(--mp-font-xs);
  line-height: 20px;
  color: var(--mp-text-secondary);
}

.detail-actions {
  display: flex;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-3);
}

.quick-actions {
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-2);
}

.quick {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--mp-space-3);
  width: 100%;
  padding: 10px var(--mp-space-3);
  border: 1px solid var(--mp-border-light);
  border-radius: var(--mp-radius);
  background: var(--mp-surface);
  text-align: left;
  font: inherit;
  color: inherit;
  cursor: pointer;
}

.quick:hover {
  background: var(--mp-surface-hover);
}

.quick:disabled {
  cursor: not-allowed;
  opacity: 0.55;
}

.quick:disabled:hover {
  background: var(--mp-surface);
}

.quick.primary {
  background: var(--mp-primary-soft);
  border-color: var(--mp-primary-soft);
}

.quick.primary:hover {
  border-color: var(--mp-primary);
}

.quick-copy {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.quick-title {
  font-size: var(--mp-font-base);
  font-weight: 600;
}

.quick-desc {
  font-size: var(--mp-font-xs);
  color: var(--mp-text-tertiary);
}

@media (max-width: 1100px) {
  .workbench-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

@media (max-width: 960px) {
  .metric-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .metric:nth-child(3) {
    border-left: none;
  }
  .metric:nth-child(n + 3) {
    border-top: 1px solid var(--mp-border-light);
  }
}

@media (max-width: 720px) {
  .metric {
    padding: var(--mp-space-3) var(--mp-space-4);
  }
  .metric-number {
    font-size: var(--mp-font-xl);
    line-height: 28px;
  }
  .tl-row {
    grid-template-columns: 56px 8px 44px minmax(0, 1fr) 40px 16px;
    gap: var(--mp-space-2);
  }
  .duration {
    display: none;
  }
}

@media (max-width: 520px) {
  .metric-strip {
    grid-template-columns: minmax(0, 1fr);
  }
  .metric,
  .metric:first-child,
  .metric:nth-child(3) {
    border-left: none;
  }
  .metric + .metric {
    border-top: 1px solid var(--mp-border-light);
  }
  .tl-row {
    grid-template-columns: 52px 8px 40px minmax(0, 1fr) 16px;
  }
  .code {
    display: none;
  }
}

.quick-arrow {
  color: var(--mp-text-tertiary);
  font-size: var(--mp-font-md);
}

.env-list {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: var(--mp-space-2);
}

.env-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: var(--mp-space-3);
}

.env-row dt {
  font-size: var(--mp-font-xs);
  color: var(--mp-text-tertiary);
}

.env-row dd {
  margin: 0;
  min-width: 0;
  text-align: right;
  font-size: var(--mp-font-sm);
  color: var(--mp-text);
}

.base-url {
  margin-top: var(--mp-space-3);
  padding-top: var(--mp-space-3);
  border-top: 1px dashed var(--mp-border-light);
}

.base-line {
  display: flex;
  align-items: center;
  gap: var(--mp-space-2);
  margin-top: var(--mp-space-1);
}

.url-text {
  flex: 1;
  min-width: 0;
  padding: 4px 8px;
  background: var(--mp-surface-hover);
  border-radius: var(--mp-radius-sm);
  font-size: var(--mp-font-xs);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.hint {
  margin: var(--mp-space-2) 0 0;
  font-size: var(--mp-font-xs);
  color: var(--mp-text-tertiary);
}

.muted {
  color: var(--mp-text-tertiary);
}

.mono {
  font-family: var(--mp-font-mono);
}
</style>
