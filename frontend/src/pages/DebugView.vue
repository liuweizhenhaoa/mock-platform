<script setup>
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import axios from 'axios'
import { ElMessage } from '../element'
import { useProjectStore } from '../store/project'
import { listHttpRules } from '../api/httpRules'
import { disableRule, enableRule } from '../api/collaboration'
import { backendBaseUrl } from '../utils/endpoint'
import { describeApiError } from '../api/client'
import { actorLabel } from '../utils/actor'
import { MISS_REASON_TEXT } from '../utils/missReason'
import { extractBatchNo } from '../utils/deepLink'
import { useJsonFormat } from '../composables/useJsonFormat'
import { confirmAction } from '../utils/confirm'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import StatusTag from '../components/ui/StatusTag.vue'
import PlatformJumpLinks from '../components/PlatformJumpLinks.vue'
import TraceExplainDialog from '../components/TraceExplainDialog.vue'
import { missCandidatesFromBody, missHintText } from '../utils/requestTrace'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()
const project = computed(() => store.currentProject)
const activeEnvironment = computed(() => store.currentEnvironment)

const form = reactive({
  method: 'GET',
  path: '/api/users/1',
  body: ''
})
const headerRows = ref([])
const queryRows = ref([])

const jsonFormat = useJsonFormat()
const bodyJson = jsonFormat.bind(
  () => form.body,
  (text) => { form.body = text },
  'Body'
)
const rules = ref([])
const rulesError = ref('')
const loading = ref(false)
const response = ref(null)
const traceId = ref('')
const matchedRule = ref(null)
// 命中追踪（R28）：未命中候选提示 + 请求级追踪解释弹窗
const traceVisible = ref(false)

const returnTo = computed(() => {
  const value = route.query.returnTo
  return typeof value === 'string' && value.startsWith('/') ? value : ''
})

async function loadRules() {
  rulesError.value = ''
  if (!store.currentId) {
    rules.value = []
    return
  }
  try {
    const { data } = await listHttpRules(store.currentId)
    rules.value = data
  } catch (error) {
    rulesError.value = error?.response?.data?.message || error?.message || '规则列表加载失败'
  }
}

watch(
  () => store.currentId,
  async () => {
    matchedRule.value = null
    await loadRules()
  },
  { immediate: true }
)

onMounted(async () => {
  if (route.query.path) form.path = String(route.query.path)
  if (route.query.method) form.method = String(route.query.method)
  if (route.query.body) form.body = String(route.query.body)
  queryRows.value = rowsFromQuery(String(route.query.query || ''))
  headerRows.value = rowsFromHeaderText(String(route.query.headers || ''))
  if (route.query.environment) {
    const environment = store.environments.find((item) => item.code === String(route.query.environment))
    if (environment) store.selectEnvironment(environment.id)
  }
  if (route.query.autoSend === '1') {
    await nextTick()
    setTimeout(send, 300)
  }
})

const requestUrl = computed(() => {
  if (!project.value) return ''
  const query = queryRows.value
    .filter((row) => row.name)
    .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
    .join('&')
  return `/mock/${project.value.code}${form.path}${query ? `?${query}` : ''}`
})

const prettyResponseBody = computed(() => {
  if (!response.value) return ''
  const body = response.value.body
  if (body === undefined || body === null) return ''
  try {
    return JSON.stringify(JSON.parse(body), null, 2)
  } catch (error) {
    return body
  }
})

const bodyError = computed(() => {
  const text = (form.body || '').trim()
  if (!text || (!text.startsWith('{') && !text.startsWith('['))) return ''
  try {
    JSON.parse(text)
    return ''
  } catch (error) {
    return `JSON 语法错误：${error.message}`
  }
})

const responseJson = computed(() => {
  const body = response.value?.body
  if (!body) return null
  if (typeof body === 'object') return body
  try {
    return JSON.parse(body)
  } catch (error) {
    return null
  }
})

const mockResultHeader = computed(() => {
  const headers = response.value?.headers || {}
  const key = Object.keys(headers).find((name) => name.toLowerCase() === 'x-mock-result')
  return String(key ? headers[key] : '').toLowerCase()
})

const missReasonCode = computed(() => {
  const payload = responseJson.value
  if (!payload || typeof payload !== 'object') return ''
  return String(payload.missReason || payload.reason || '').toUpperCase()
})

const isMissResponse = computed(() => {
  if (!response.value || response.value.status === 0) return false
  // A rule may intentionally return 404; X-Mock-Result: HIT tells us it matched.
  if (mockResultHeader.value === 'hit') return false
  if (mockResultHeader.value === 'miss') return true
  return response.value.status === 404
})

const missCandidates = computed(() => missCandidatesFromBody(responseJson.value))
const missHint = computed(() => missHintText(responseJson.value))

const missReasonText = computed(() => {
  if (!isMissResponse.value) return ''
  if (missReasonCode.value) {
    return MISS_REASON_TEXT[missReasonCode.value] || `请求未命中（${missReasonCode.value}）。`
  }
  return response.value?.status === 404
    ? '没有命中任何 Mock 规则；平台返回 404，未透传真实后端。'
    : '请求没有命中 Mock 规则。'
})

const missEnvText = computed(() =>
  activeEnvironment.value?.code
    ? `X-Mock-Env: ${activeEnvironment.value.code}`
    : '未选择环境：请求缺少 X-Mock-Env 会返回 400 MISSING_ENV'
)

const effectiveHeaders = computed(() => {
  const headers = {}
  for (const row of headerRows.value) {
    const name = (row.name || '').trim()
    if (name) headers[name] = row.value ?? ''
  }
  if (form.body && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = 'application/json'
  }
  if (activeEnvironment.value?.code && !Object.keys(headers).some((key) => key.toLowerCase() === 'x-mock-env')) {
    headers['X-Mock-Env'] = activeEnvironment.value.code
  }
  return headers
})

const responseBatchNo = computed(() => extractBatchNo({
  headerText: headerRows.value
    .filter((row) => (row.name || '').trim())
    .map((row) => `${row.name}: ${row.value ?? ''}`)
    .join('\n'),
  headers: effectiveHeaders.value,
  responseHeaders: response.value?.headers,
  body: response.value?.body
}))

function rowsFromQuery(query) {
  if (!query) return []
  return query
    .replace(/^\?/, '')
    .split('&')
    .filter(Boolean)
    .map((pair) => {
      const index = pair.indexOf('=')
      return index < 0
        ? { name: decodeURIComponent(pair), value: '' }
        : { name: decodeURIComponent(pair.slice(0, index)), value: decodeURIComponent(pair.slice(index + 1)) }
    })
}

function rowsFromHeaderText(text) {
  if (!text || !text.trim()) return []
  return text
    .split('\n')
    .filter((line) => line.trim())
    .map((line) => {
      const index = line.indexOf(':')
      return index < 0
        ? { name: line.trim(), value: '' }
        : { name: line.slice(0, index).trim(), value: line.slice(index + 1).trim() }
    })
}

function rowsFromJson(json) {
  if (!json) return []
  try {
    const parsed = typeof json === 'string' ? JSON.parse(json) : json
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') return []
    return Object.entries(parsed).map(([name, value]) => ({
      name,
      value: value === null || value === undefined ? '' : String(value)
    }))
  } catch (error) {
    return []
  }
}

function addRow(rows) {
  rows.value.push({ name: '', value: '' })
}

function removeRow(rows, index) {
  rows.value.splice(index, 1)
}

function fillFromRule(ruleId) {
  const rule = rules.value.find((item) => item.id === ruleId)
  if (!rule) return
  form.method = rule.method === 'ANY' ? 'GET' : rule.method
  form.path = rule.path
  const environment = store.environments.find((item) => item.id === rule.environmentId)
  if (environment) store.selectEnvironment(environment.id)
  queryRows.value = rowsFromJson(rule.matchQuery)
  headerRows.value = rowsFromJson(rule.matchHeaders)
  fillBodyFromRule(rule)
}

function fillBodyFromRule(rule) {
  if (!rule.bodyMatchValue || !rule.bodyMatchType || rule.bodyMatchType === 'NONE') {
    form.body = ''
    return
  }
  if (rule.bodyMatchType === 'JSON') {
    try {
      form.body = JSON.stringify(JSON.parse(rule.bodyMatchValue), null, 2)
      return
    } catch (error) {
      // fall through to the raw value
    }
  }
  form.body = rule.bodyMatchValue
}

async function send() {
  if (!project.value) {
    ElMessage.warning('请先选择项目')
    return
  }
  if (bodyError.value) {
    ElMessage.error(bodyError.value)
    return
  }
  const headers = effectiveHeaders.value
  loading.value = true
  response.value = null
  traceId.value = ''
  matchedRule.value = null
  const startedAt = performance.now()
  try {
    const result = await axios.request({
      url: requestUrl.value,
      method: form.method,
      headers,
      data: form.body || undefined,
      validateStatus: () => true,
      transformResponse: [(data) => data]
    })
    traceId.value = result.headers['x-mock-trace-id'] || ''
    const matchedId = Number(result.headers['x-mock-rule-id'])
    matchedRule.value = matchedId ? rules.value.find((rule) => rule.id === matchedId) || null : null
    response.value = {
      status: result.status,
      statusText: result.statusText,
      durationMs: Math.round(performance.now() - startedAt),
      headers: result.headers,
      body: result.data
    }
  } catch (error) {
    response.value = {
      status: 0,
      statusText: 'NETWORK ERROR',
      durationMs: Math.round(performance.now() - startedAt),
      headers: {},
      body: error.message
    }
  } finally {
    loading.value = false
  }
}

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/${section}`
}

function openLogs() {
  router.push({
    path: sectionPath('logs'),
    query: {
      ...(traceId.value ? { traceId: traceId.value } : {}),
      returnTo: route.path
    }
  })
}

function openRelatedLogs() {
  const path = String(form.path || '').trim()
  router.push({
    path: sectionPath('logs'),
    query: {
      type: 'HTTP',
      ...(traceId.value ? { traceId: traceId.value } : {}),
      ...(path ? { path } : {}),
      returnTo: route.path
    }
  })
}

async function stopMatchedRule() {
  if (!matchedRule.value) return
  const rule = matchedRule.value
  if (!(await confirmAction(
    `停用「${rule.name}」？停用后该请求返回 404 NO_RULE，不会回落真实接口。`,
    '停用规则',
    { type: 'warning' }
  ))) return
  try {
    await disableRule(
      store.currentId,
      'HTTP',
      rule.id,
      '从调试面板停用',
      { skipGlobalError: true }
    )
    ElMessage.success('已停用规则')
    await loadRules()
  } catch (error) {
    ElMessage.error(describeApiError(error, '停用规则失败'))
  }
}

async function enableMatchedOneHour() {
  if (!matchedRule.value) return
  try {
    await enableRule(
      store.currentId,
      'HTTP',
      matchedRule.value.id,
      { minutes: 60 },
      { skipGlobalError: true }
    )
    ElMessage.success('已开启 1 小时')
    await loadRules()
  } catch (error) {
    ElMessage.error(describeApiError(error, '开启规则失败'))
  }
}

function statusType(code) {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400 || code === 0) return 'danger'
  return 'warning'
}

function statusLabel(code, text) {
  return `${code} ${text || ''}`.trim()
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="调试台"
      :subtitle="project
        ? `发送真实请求，查看命中规则与响应 · 当前环境 ${activeEnvironment ? activeEnvironment.name + ' (' + activeEnvironment.code + ')' : '未选择环境'}`
        : '发送真实请求，定位规则命中情况'"
    >
      <template #actions>
        <el-button v-if="returnTo" @click="router.push(returnTo)">返回来源</el-button>
        <StatusTag v-if="activeEnvironment" status="success" :label="`自动注入 X-Mock-Env: ${activeEnvironment.code}`" />
        <StatusTag v-else status="warning" label="未选择环境" />
      </template>
    </PageHeader>

    <EmptyState
      v-if="!project"
      title="还没有可用的项目"
      description="调试请求需要项目上下文，先创建或加入一个项目。"
    >
      <template #actions>
        <el-button type="primary" @click="$router.push('/projects')">前往项目与成员</el-button>
      </template>
    </EmptyState>

    <div v-else class="debug-grid">
      <section class="panel">
        <div class="panel-head">
          <h3 class="panel-title">请求</h3>
        </div>
        <ErrorState v-if="rulesError" title="规则列表加载失败" :message="rulesError" @retry="loadRules" />
        <el-select
          v-else
          placeholder="从规则填充完整请求"
          class="full-width rule-picker"
          @change="fillFromRule"
        >
          <el-option
            v-for="rule in rules"
            :key="rule.id"
            :label="`${rule.method} ${rule.path} (${rule.name}) · ${store.environments.find((env) => env.id === rule.environmentId)?.code || '未知环境'}`"
            :value="rule.id"
          />
        </el-select>
        <el-form label-position="top" @submit.prevent>
          <div class="request-line">
            <el-form-item label="方法">
              <el-select v-model="form.method" class="full-width">
                <el-option v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS']" :key="m" :label="m" :value="m" />
              </el-select>
            </el-form-item>
            <el-form-item label="路径">
              <el-input v-model="form.path" placeholder="/api/users/1" />
            </el-form-item>
          </div>

          <el-form-item label="Query">
            <div class="kv-editor">
              <div v-for="(row, index) in queryRows" :key="`q-${index}`" class="kv-row">
                <el-input v-model="row.name" size="small" placeholder="参数名" />
                <el-input v-model="row.value" size="small" placeholder="参数值" />
                <el-button size="small" text type="danger" @click="removeRow(queryRows, index)">删除</el-button>
              </div>
              <el-button size="small" plain @click="addRow(queryRows)">+ 添加 Query 参数</el-button>
            </div>
          </el-form-item>

          <el-form-item label="Headers">
            <div class="kv-editor">
              <div v-for="(row, index) in headerRows" :key="`h-${index}`" class="kv-row">
                <el-input v-model="row.name" size="small" placeholder="Header 名" />
                <el-input v-model="row.value" size="small" placeholder="值" />
                <el-button size="small" text type="danger" @click="removeRow(headerRows, index)">删除</el-button>
              </div>
              <el-button size="small" plain @click="addRow(headerRows)">+ 添加 Header</el-button>
              <div class="field-hint">发送时自动补充 Content-Type 与 X-Mock-Env。</div>
            </div>
          </el-form-item>

          <el-form-item label="Body" :error="bodyError">
            <div class="json-format-tools">
              <el-button
                size="small"
                link
                title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
                @mousedown.prevent
                @click="bodyJson.format"
              >格式化</el-button>
            </div>
            <el-input
              v-model="form.body"
              type="textarea"
              :rows="7"
              class="mono"
              placeholder='{"id":1}'
              @blur="bodyJson.onBlur"
              @paste="bodyJson.onPaste"
            />
          </el-form-item>
          <div class="panel-actions">
            <el-button type="primary" :loading="loading" :disabled="Boolean(bodyError)" @click="send">发送请求</el-button>
          </div>
        </el-form>
        <div class="url-line mono">完整 URL：{{ backendBaseUrl }}{{ requestUrl }}</div>
      </section>

      <section class="panel response-panel">
        <div class="panel-head">
          <h3 class="panel-title">响应</h3>
          <div class="toolbar">
            <el-button v-if="traceId" size="small" text type="primary" data-testid="debug-trace-explain"
              @click="traceVisible = true">追踪解释</el-button>
            <el-button v-if="traceId" size="small" text type="primary" @click="openLogs">查看本次日志</el-button>
          </div>
        </div>
        <EmptyState
          v-if="!response"
          title="尚未发送请求"
          description="填写左侧请求信息后发送，这里会展示状态、命中规则与响应内容。"
          icon="terminal"
        />
        <div v-else>
          <div class="response-meta">
            <StatusTag :status="statusType(response.status)" :label="statusLabel(response.status, response.statusText)" />
            <PtBadge v-if="traceId" tone="ok" class="mono trace-tag">{{ traceId }}</PtBadge>
            <span class="muted">耗时 {{ response.durationMs }} ms</span>
            <PlatformJumpLinks :batch="responseBatchNo" :trace-id="traceId" variant="link" />
          </div>
          <div v-if="isMissResponse" class="miss-card" data-testid="debug-miss-card">
            <div class="miss-head">
              <span class="miss-kicker">未命中</span>
              <b>请求没有命中 Mock 规则</b>
              <code v-if="missReasonCode" class="miss-code mono">{{ missReasonCode }}</code>
            </div>
            <p class="miss-reason">{{ missReasonText }}</p>
            <p v-if="missHint" class="miss-hint" data-testid="debug-miss-hint">{{ missHint }}</p>
            <div v-if="missCandidates.length" class="miss-candidates" data-testid="debug-miss-candidates">
              <div class="miss-candidates-title">最接近的候选（{{ missCandidates.length }} 条）</div>
              <div v-for="row in missCandidates" :key="`miss-${row.ruleId}`" class="miss-candidate-row">
                <span class="mono miss-candidate-rule">{{ row.label }}</span>
                <PtBadge tone="warn">差 {{ row.failedCount }} 个条件</PtBadge>
                <span class="miss-candidate-reason">{{ row.firstFailure || '条件全部满足但未被选中' }}</span>
              </div>
            </div>
            <ol class="miss-steps">
              <li><b>环境头</b><span>本次发送 {{ missEnvText }}</span></li>
              <li><b>路径</b><span>请求 {{ form.path || '/' }} 是否与规则路径一致</span></li>
              <li><b>规则状态</b><span>目标规则是否已停用或过期</span></li>
            </ol>
            <div class="miss-actions">
              <el-button v-if="traceId" size="small" type="primary" plain data-testid="debug-miss-trace"
                @click="traceVisible = true">追踪解释</el-button>
              <el-button size="small" data-testid="debug-related-logs" @click="openRelatedLogs">查看相关日志</el-button>
            </div>
          </div>
          <div v-if="matchedRule" class="match-banner">
            <div class="match-copy">
              <span class="pt-badge pt-badge--ok">命中</span>
              <span>规则 #{{ matchedRule.id }}「{{ matchedRule.name }}」</span>
              <span class="muted">owner {{ actorLabel(matchedRule.createdBy) }}</span>
            </div>
            <div class="match-actions">
              <el-button link type="danger" size="small" @click="stopMatchedRule">停用这条规则</el-button>
              <el-button link type="primary" size="small" @click="enableMatchedOneHour">临时开启 1 小时</el-button>
            </div>
          </div>
          <div class="response-block">
            <div class="block-label">响应头</div>
            <pre class="json-box response-headers">{{ JSON.stringify(response.headers, null, 2) }}</pre>
          </div>
          <div class="response-block">
            <div class="block-label">响应体</div>
            <pre class="json-box">{{ prettyResponseBody }}</pre>
          </div>
        </div>
      </section>
    </div>

    <TraceExplainDialog
      v-model="traceVisible"
      :project-id="store.currentId"
      :initial-trace-id="traceId"
    />
  </div>
</template>

<style scoped>
.debug-grid {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: var(--pt-space-4);
  align-items: stretch;
}

.debug-grid > .panel {
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.response-panel :deep(.pt-empty) {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  min-height: 360px;
}

.response-panel > div:not(.panel-head) {
  min-width: 0;
}

@media (max-width: 1100px) {
  .debug-grid {
    grid-template-columns: minmax(0, 1fr);
  }
}

.panel {
  padding: 16px;
  background: var(--pt-panel);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-panel);
  box-shadow: var(--pt-shadow-card);
}

.panel-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-2);
  margin-bottom: 14px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--pt-line-soft);
}

.panel-title {
  margin: 0;
  font-size: 10.5px;
  line-height: 16px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.panel-actions {
  display: flex;
  gap: var(--pt-space-2);
}

.rule-picker {
  margin-bottom: var(--pt-space-4);
}

.request-line {
  display: grid;
  grid-template-columns: 140px minmax(0, 1fr);
  gap: var(--pt-space-3);
}

.full-width {
  width: 100%;
}

.kv-editor {
  width: 100%;
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
}

.kv-editor > .el-button {
  align-self: flex-start;
}

.kv-row {
  display: flex;
  gap: 6px;
  align-items: center;
}

.field-hint {
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.url-line {
  margin-top: var(--pt-space-4);
  padding: 7px 10px;
  border: 1px solid var(--pt-line-soft);
  border-radius: 7px;
  background: var(--pt-panel-2);
  color: var(--pt-muted);
  font-size: 11px;
  word-break: break-all;
}

.response-meta {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-3);
}

.trace-tag {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
}

.miss-card {
  margin-bottom: var(--pt-space-3);
  padding: var(--pt-space-3);
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-md);
  background: var(--pt-warn-soft);
}

.miss-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: var(--pt-font-xs);
  color: var(--pt-text);
}

.miss-kicker {
  padding: 1px 6px;
  border: 1px solid var(--pt-warn-line);
  border-radius: var(--pt-r-pill);
  color: var(--pt-warn-text);
  font-weight: 600;
}

.miss-code {
  margin-left: auto;
  padding: 1px 5px;
  border-radius: var(--pt-r-sm);
  background: var(--pt-panel);
  color: var(--pt-warn-text);
  font-size: 10.5px;
}

.miss-reason {
  margin: 8px 0 0;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-text);
}

.miss-hint {
  margin: 6px 0 8px;
  font-size: 12px;
  line-height: 1.6;
}

.miss-candidates {
  margin: 0 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.miss-candidates-title {
  margin-bottom: 6px;
  font-size: 11.5px;
  font-weight: 600;
}

.miss-candidate-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  font-size: 11.5px;
  line-height: 1.6;
}

.miss-candidate-rule {
  font-weight: 600;
  overflow-wrap: anywhere;
}

.miss-candidate-reason {
  color: var(--pt-muted);
}

.miss-steps {
  margin: 8px 0 0;
  padding-left: 18px;
  display: grid;
  gap: 3px;
  font-size: var(--pt-font-xs);
  line-height: var(--pt-lh-xs);
  color: var(--pt-muted);
}

.miss-steps b {
  margin-right: 5px;
  color: var(--pt-text);
}

.miss-actions {
  margin-top: 10px;
}

.match-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  padding: var(--pt-space-3);
  margin-bottom: var(--pt-space-3);
  background: var(--pt-ok-soft);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  font-size: var(--pt-font-xs);
  color: var(--pt-text);
}

.match-copy {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  min-width: 0;
}

.match-actions {
  display: flex;
  gap: var(--pt-space-2);
}

.response-block {
  margin-top: var(--pt-space-3);
}

.block-label {
  margin-bottom: 5px;
  font-size: 10.5px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--pt-faint);
}

.response-headers {
  max-height: 150px;
}
</style>
