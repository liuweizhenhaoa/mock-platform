<script setup>
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import axios from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { listHttpRules } from '../api/httpRules'
import { disableRule, enableRule } from '../api/collaboration'
import { backendBaseUrl } from '../utils/endpoint'
import { actorLabel } from '../utils/actor'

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
const rules = ref([])
const loading = ref(false)
const response = ref(null)
const traceId = ref('')
const matchedRule = ref(null)

async function loadRules() {
  if (!store.currentId) {
    rules.value = []
    return
  }
  const { data } = await listHttpRules(store.currentId)
  rules.value = data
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
  router.push({ path: sectionPath('logs'), query: traceId.value ? { traceId: traceId.value } : {} })
}

async function stopMatchedRule() {
  if (!matchedRule.value) return
  const rule = matchedRule.value
  await ElMessageBox.confirm(
    `停用「${rule.name}」？停用后该请求返回 404 NO_RULE，不会回落真实接口。`,
    '停用规则',
    { type: 'warning' }
  )
  await disableRule(store.currentId, 'HTTP', rule.id, '从调试面板停用')
  ElMessage.success('已停用规则')
  await loadRules()
}

async function enableMatchedOneHour() {
  if (!matchedRule.value) return
  await enableRule(store.currentId, 'HTTP', matchedRule.value.id, { minutes: 60 })
  ElMessage.success('已开启 1 小时')
  await loadRules()
}

function statusType(code) {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400) return 'danger'
  return 'warning'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        调试面板
        <small v-if="project">
          请求 {{ project.code }}<template v-if="activeEnvironment"> / {{ activeEnvironment.code }}</template>
        </small>
      </h2>
      <div class="toolbar">
        <el-tag v-if="activeEnvironment" type="success">
          自动注入 X-Mock-Env: {{ activeEnvironment.code }}
        </el-tag>
        <el-tag v-else type="warning">未选择环境</el-tag>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
    />

    <el-row v-else :gutter="16">
      <el-col :span="12">
        <el-card shadow="never">
          <div class="toolbar" style="margin-bottom: 12px">
            <el-select placeholder="从规则填充完整请求" style="width: 100%" @change="fillFromRule">
              <el-option
                v-for="rule in rules"
                :key="rule.id"
                :label="`${rule.method} ${rule.path} (${rule.name}) · ${store.environments.find((env) => env.id === rule.environmentId)?.code || '未知环境'}`"
                :value="rule.id"
              />
            </el-select>
          </div>
          <el-form label-width="76px">
            <el-row :gutter="10">
              <el-col :span="9">
                <el-form-item label="方法">
                  <el-select v-model="form.method" style="width: 100%">
                    <el-option v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS']" :key="m" :label="m" :value="m" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :span="15">
                <el-form-item label="路径">
                  <el-input v-model="form.path" placeholder="/api/users/1" />
                </el-form-item>
              </el-col>
            </el-row>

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
                <div class="muted">发送时自动补充 Content-Type 与 X-Mock-Env。</div>
              </div>
            </el-form-item>

            <el-form-item label="Body" :error="bodyError">
              <el-input v-model="form.body" type="textarea" :rows="7" class="mono" placeholder='{"id":1}' />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="loading" :disabled="Boolean(bodyError)" @click="send">发送请求</el-button>
            </el-form-item>
          </el-form>
          <div class="muted mono" style="word-break: break-all">完整 URL：{{ backendBaseUrl }}{{ requestUrl }}</div>
        </el-card>
      </el-col>

      <el-col :span="12">
        <el-card shadow="never">
          <div class="response-head">
            <h4>响应</h4>
            <div class="toolbar">
              <el-tag v-if="traceId" type="success" class="mono">{{ traceId }}</el-tag>
              <el-button v-if="traceId" size="small" @click="openLogs">查看本次日志</el-button>
            </div>
          </div>
          <div v-if="!response" class="empty-tip">尚未发送请求</div>
          <div v-else>
            <div class="toolbar" style="margin-bottom: 10px">
              <el-tag :type="statusType(response.status)">{{ response.status }} {{ response.statusText }}</el-tag>
              <span class="muted">耗时 {{ response.durationMs }} ms</span>
            </div>
            <el-alert v-if="matchedRule" type="success" :closable="false" style="margin-bottom: 10px">
              <template #title>
                命中规则 #{{ matchedRule.id }}「{{ matchedRule.name }}」· owner {{ actorLabel(matchedRule.createdBy) }}
                <el-button link type="danger" size="small" @click="stopMatchedRule">停用这条规则</el-button>
                <el-button link type="primary" size="small" @click="enableMatchedOneHour">临时开启 1 小时</el-button>
              </template>
            </el-alert>
            <div class="muted">响应头</div>
            <div class="json-box" style="max-height: 150px">{{ JSON.stringify(response.headers, null, 2) }}</div>
            <div class="muted" style="margin-top: 10px">响应体</div>
            <div class="json-box">{{ prettyResponseBody }}</div>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<style scoped>
.kv-editor {
  width: 100%;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.kv-row {
  display: flex;
  gap: 6px;
  align-items: center;
}

.response-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.response-head h4 {
  margin: 0;
}
</style>
