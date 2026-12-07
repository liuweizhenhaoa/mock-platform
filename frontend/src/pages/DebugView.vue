<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import axios from 'axios'
import { ElMessage } from 'element-plus'
import { useProjectStore } from '../store/project'
import { listHttpRules } from '../api/httpRules'
import { backendBaseUrl } from '../utils/endpoint'

const store = useProjectStore()
const route = useRoute()
const project = computed(() => store.currentProject)
const activeEnvironment = computed(() => store.currentEnvironment)

const form = reactive({
  method: 'GET',
  path: '/api/users/1',
  headersText: '{}',
  queryString: '',
  body: ''
})
const rules = ref([])
const loading = ref(false)
const response = ref(null)

watch(
  () => store.currentId,
  async (id) => {
    rules.value = []
    if (!id) return
    const { data } = await listHttpRules(id)
    rules.value = data
  },
  { immediate: true }
)

onMounted(() => {
  if (route.query.path) form.path = String(route.query.path)
  if (route.query.method) form.method = String(route.query.method)
  const environmentCode = route.query.environment ? String(route.query.environment) : ''
  if (environmentCode) {
    const environment = store.environments.find((item) => item.code === environmentCode)
    if (environment) store.selectEnvironment(environment.id)
  }
})

const requestUrl = computed(() => {
  if (!project.value) return ''
  const query = form.queryString.trim().replace(/^\?/, '')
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

function fillFromRule(ruleId) {
  const rule = rules.value.find((item) => item.id === ruleId)
  if (!rule) return
  form.method = rule.method === 'ANY' ? 'GET' : rule.method
  form.path = rule.path
  const environment = store.environments.find((item) => item.id === rule.environmentId)
  if (environment) store.selectEnvironment(environment.id)
  const query = rule.matchQuery ? JSON.parse(rule.matchQuery) : null
  form.queryString = query
    ? Object.entries(query)
        .filter(([, value]) => value !== '*')
        .map(([key, value]) => `${encodeURIComponent(key)}=${encodeURIComponent(value)}`)
        .join('&')
    : ''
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

function parseHeaders() {
  if (!form.headersText || !form.headersText.trim()) return {}
  let parsed
  try {
    parsed = JSON.parse(form.headersText)
  } catch (error) {
    throw new Error('Headers 不是合法 JSON')
  }
  if (parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
    throw new Error('Headers 必须是 JSON 对象')
  }
  return parsed
}

async function send() {
  if (!project.value) {
    ElMessage.warning('请先选择项目')
    return
  }
  let headers
  try {
    headers = parseHeaders()
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  if (form.body && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = 'application/json'
  }
  // X-Mock-Env only accepts the immutable environment code. The selected environment is
  // injected automatically unless the headers editor already sets it explicitly.
  if (activeEnvironment.value?.code && !Object.keys(headers).some((key) => key.toLowerCase() === 'x-mock-env')) {
    headers['X-Mock-Env'] = activeEnvironment.value.code
  }
  loading.value = true
  response.value = null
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

function statusType(code) {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400) return 'danger'
  return 'warning'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">调试面板 <small>直接请求平台 Mock 入口</small></h2>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
    />

    <el-row v-else :gutter="16">
      <el-col :span="11">
        <el-card shadow="never">
          <div class="toolbar" style="margin-bottom: 12px">
            <span class="muted">请求环境</span>
            <el-tag v-if="activeEnvironment" type="success">
              {{ activeEnvironment.name }} ({{ activeEnvironment.code }})
            </el-tag>
            <el-tag v-else type="warning">未选择环境</el-tag>
            <span class="muted">发送时自动注入 X-Mock-Env: 环境编码</span>
          </div>
          <el-form label-width="80px">
            <el-form-item label="从规则填充">
              <el-select placeholder="选择 HTTP 规则" style="width: 100%" @change="fillFromRule">
                <el-option
                  v-for="rule in rules"
                  :key="rule.id"
                  :label="`${rule.method} ${rule.path} (${rule.name}) · ${store.environments.find((env) => env.id === rule.environmentId)?.code || '未知环境'}`"
                  :value="rule.id"
                />
              </el-select>
            </el-form-item>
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
              <el-input v-model="form.queryString" placeholder="keyword=mock&page=1" />
            </el-form-item>
            <el-form-item label="Headers">
              <el-input v-model="form.headersText" type="textarea" :rows="3" class="mono" placeholder='{"X-Debug":"1"}' />
            </el-form-item>
            <el-form-item label="Body">
              <el-input v-model="form.body" type="textarea" :rows="5" class="mono" placeholder='{"id":1}' />
              <div class="muted">请求体参与 EXACT / CONTAINS / JSON 子集匹配；上限 1MB。</div>
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="loading" @click="send">发送请求</el-button>
            </el-form-item>
          </el-form>
          <div class="muted mono">URL: {{ backendBaseUrl }}{{ requestUrl }}</div>
        </el-card>
      </el-col>

      <el-col :span="13">
        <el-card shadow="never">
          <h4 style="margin-top: 0">响应</h4>
          <div v-if="!response" class="empty-tip">尚未发送请求</div>
          <div v-else>
            <div class="toolbar" style="margin-bottom: 10px">
              <el-tag :type="statusType(response.status)">{{ response.status }} {{ response.statusText }}</el-tag>
              <span class="muted">耗时 {{ response.durationMs }} ms</span>
            </div>
            <div class="muted">响应头</div>
            <div class="json-box" style="max-height: 140px">{{ JSON.stringify(response.headers, null, 2) }}</div>
            <div class="muted" style="margin-top: 10px">响应体</div>
            <div class="json-box">{{ prettyResponseBody }}</div>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>
