<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { listEnvironments } from '../api/projects'
import { exampleMockUrl, mockBaseUrl } from '../utils/endpoint'
import {
  createHttpRule,
  deleteHttpRule,
  listHttpRules,
  updateHttpRule
} from '../api/httpRules'

const store = useProjectStore()
const router = useRouter()

const rules = ref([])
const environments = ref([])
const loading = ref(false)
const dialogVisible = ref(false)
const editingId = ref(null)

const form = reactive({
  name: '',
  path: '',
  method: 'GET',
  bodyMatchType: 'NONE',
  bodyMatchValue: '',
  statusCode: 200,
  contentType: 'application/json',
  responseBody: '{\n  "ok": true\n}',
  delayMs: 0,
  priority: 0,
  enabled: true,
  environmentId: null
})
const headersText = ref('{}')
const queryText = ref('{}')
const responseHeaderRows = ref([])

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const entryBase = computed(() => mockBaseUrl(project.value?.code))
// The top switcher is the single environment scope: the list always follows it.
const filteredRules = computed(() => {
  const environmentId = store.currentEnvironmentId
  return environmentId
    ? rules.value.filter((rule) => rule.environmentId === environmentId)
    : rules.value
})

watch(
  () => store.currentId,
  async (id) => {
    rules.value = []
    environments.value = []
    if (!id) return
    await loadRules()
    const { data } = await listEnvironments(id)
    environments.value = data
  },
  { immediate: true }
)

function envName(id) {
  return environments.value.find((environment) => environment.id === id)?.name || '-'
}

function envCode(id) {
  return environments.value.find((environment) => environment.id === id)?.code || ''
}

async function loadRules() {
  if (!store.currentId) return
  loading.value = true
  try {
    const { data } = await listHttpRules(store.currentId)
    rules.value = data
  } finally {
    loading.value = false
  }
}

function prettyJson(text) {
  if (!text) return '{}'
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch (error) {
    return text
  }
}

function parseJsonObject(text, label) {
  if (!text || !text.trim()) return null
  let parsed
  try {
    parsed = JSON.parse(text)
  } catch (error) {
    throw new Error(`${label} 不是合法 JSON`)
  }
  if (parsed === null || Array.isArray(parsed) || typeof parsed !== 'object') {
    throw new Error(`${label} 必须是 JSON 对象`)
  }
  return parsed
}

function responseHeaderRowsOf(rule) {
  const headers = rule.responseHeaders || {}
  const rows = []
  for (const [name, values] of Object.entries(headers)) {
    const list = Array.isArray(values) ? values : [values]
    for (const value of list) rows.push({ name, value: value ?? '' })
  }
  return rows
}

function addResponseHeaderRow() {
  responseHeaderRows.value.push({ name: '', value: '' })
}

function removeResponseHeaderRow(index) {
  responseHeaderRows.value.splice(index, 1)
}

function responseHeaderCount(rule) {
  const headers = rule.responseHeaders || {}
  return Object.values(headers).reduce(
    (total, values) => total + (Array.isArray(values) ? values.length : 1),
    0
  )
}

function buildResponseHeaders() {
  const headers = {}
  for (const row of responseHeaderRows.value) {
    const name = (row.name || '').trim()
    if (!name) {
      if ((row.value || '').trim()) throw new Error('响应头名称不能为空')
      continue
    }
    if (!headers[name]) headers[name] = []
    headers[name].push(row.value ?? '')
  }
  return headers
}

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    name: '',
    path: '/api/example',
    method: 'GET',
    bodyMatchType: 'NONE',
    bodyMatchValue: '',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{\n  "ok": true\n}',
    delayMs: 0,
    priority: 0,
    enabled: true,
    environmentId: store.currentEnvironmentId ?? environments.value[0]?.id ?? null
  })
  headersText.value = '{}'
  queryText.value = '{}'
  responseHeaderRows.value = []
  dialogVisible.value = true
}

function openEdit(rule) {
  editingId.value = rule.id
  Object.assign(form, {
    name: rule.name,
    path: rule.path,
    method: rule.method,
    bodyMatchType: rule.bodyMatchType || 'NONE',
    bodyMatchValue: rule.bodyMatchValue || '',
    statusCode: rule.statusCode,
    contentType: rule.contentType,
    responseBody: rule.responseBody || '',
    delayMs: rule.delayMs,
    priority: rule.priority,
    enabled: rule.enabled,
    environmentId: rule.environmentId
  })
  headersText.value = prettyJson(rule.matchHeaders)
  queryText.value = prettyJson(rule.matchQuery)
  responseHeaderRows.value = responseHeaderRowsOf(rule)
  dialogVisible.value = true
}

async function save() {
  if (!form.name || !form.path) {
    ElMessage.warning('请填写规则名称和路径')
    return
  }
  if (!form.environmentId) {
    ElMessage.warning('请选择环境；规则必须且只能属于一个环境')
    return
  }
  if (form.bodyMatchType !== 'NONE' && !(form.bodyMatchValue || '').trim()) {
    ElMessage.warning('请填写 Body 匹配内容')
    return
  }
  if (form.bodyMatchType === 'JSON') {
    try {
      JSON.parse(form.bodyMatchValue)
    } catch (error) {
      ElMessage.error('Body JSON 不是合法 JSON')
      return
    }
  }
  let matchHeaders
  let matchQuery
  let responseHeaders
  try {
    matchHeaders = parseJsonObject(headersText.value, 'Headers 匹配')
    matchQuery = parseJsonObject(queryText.value, 'Query 匹配')
    responseHeaders = buildResponseHeaders()
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  const payload = {
    ...form,
    bodyMatchValue: form.bodyMatchType === 'NONE' ? null : form.bodyMatchValue,
    matchHeaders,
    matchQuery,
    responseHeaders
  }
  try {
    if (editingId.value) {
      await updateHttpRule(editingId.value, payload)
    } else {
      await createHttpRule(store.currentId, payload)
    }
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '保存失败')
    return
  }
  dialogVisible.value = false
  await loadRules()
  if (form.environmentId && form.environmentId !== store.currentEnvironmentId) {
    store.selectEnvironment(form.environmentId)
  }
  ElMessage.success('保存成功')
}

async function remove(rule) {
  await ElMessageBox.confirm(`确定删除规则「${rule.name}」吗？`, '删除规则', { type: 'warning' })
  await deleteHttpRule(rule.id)
  await loadRules()
  ElMessage.success('已删除')
}

async function copyMockUrl(rule) {
  const url = exampleMockUrl(project.value?.code, rule.path)
  const hint = rule.environmentId ? `；请求头 X-Mock-Env: ${envCode(rule.environmentId)}` : ''
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success(`已复制：${url}${hint}`)
  } catch (error) {
    ElMessage.info(url)
  }
}

function openDebug(rule) {
  router.push({
    path: '/debug',
    query: {
      method: rule.method === 'ANY' ? 'GET' : rule.method,
      path: rule.path,
      environment: envCode(rule.environmentId)
    }
  })
}

function methodTag(method) {
  const map = { GET: 'success', POST: 'primary', PUT: 'warning', DELETE: 'danger', PATCH: 'info' }
  return map[method] || 'info'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        HTTP Mock
        <small v-if="project">项目 {{ project.code }} · 入口 {{ entryBase }}/**</small>
      </h2>
      <div class="toolbar">
        <el-tag v-if="currentEnvironment" type="info">
          列表环境：{{ currentEnvironment.name }} ({{ currentEnvironment.code }})
        </el-tag>
        <span v-else class="muted">未选择环境</span>
        <el-button @click="loadRules">刷新</el-button>
        <el-button type="primary" :disabled="!project" @click="openCreate">新建规则</el-button>
      </div>
    </div>

    <el-alert
      v-if="!project"
      type="info"
      :closable="false"
      title="请先在「项目 / 环境」中选择或创建项目"
      style="margin-bottom: 16px"
    />

    <el-table v-if="project" :data="filteredRules" v-loading="loading" border>
      <el-table-column prop="name" label="规则名称" min-width="160" fixed="left" show-overflow-tooltip />
      <el-table-column label="环境" width="140">
        <template #default="{ row }">
          <el-tag size="small" type="info">{{ envName(row.environmentId) }}</el-tag>
          <div class="muted mono">{{ envCode(row.environmentId) }}</div>
        </template>
      </el-table-column>
      <el-table-column label="方法" width="90">
        <template #default="{ row }">
          <el-tag :type="methodTag(row.method)" size="small">{{ row.method }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="路径" min-width="200">
        <template #default="{ row }"><span class="mono">{{ row.path }}</span></template>
      </el-table-column>
      <el-table-column label="匹配条件" min-width="210">
        <template #default="{ row }">
          <div v-if="row.matchHeaders" class="muted mono">H: {{ row.matchHeaders }}</div>
          <div v-if="row.matchQuery" class="muted mono">Q: {{ row.matchQuery }}</div>
          <div v-if="row.bodyMatchType && row.bodyMatchType !== 'NONE'">
            <el-tag size="small" type="warning">Body {{ row.bodyMatchType }}</el-tag>
            <span class="muted mono body-preview"> {{ row.bodyMatchValue }}</span>
          </div>
          <span v-if="!row.matchHeaders && !row.matchQuery && (!row.bodyMatchType || row.bodyMatchType === 'NONE')" class="muted">
            仅路径 / 方法
          </span>
        </template>
      </el-table-column>
      <el-table-column label="响应头" width="90">
        <template #default="{ row }">
          <span class="muted">{{ responseHeaderCount(row) }} 条</span>
        </template>
      </el-table-column>
      <el-table-column prop="statusCode" label="状态码" width="80" />
      <el-table-column prop="delayMs" label="延迟(ms)" width="90" />
      <el-table-column prop="priority" label="优先级" width="80" />
      <el-table-column label="启用" width="80">
        <template #default="{ row }">
          <el-tag :type="row.enabled ? 'success' : 'info'" size="small">{{ row.enabled ? '是' : '否' }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="280" fixed="right">
        <template #default="{ row }">
          <el-button size="small" @click="copyMockUrl(row)">复制地址</el-button>
          <el-button size="small" plain type="primary" @click="openDebug(row)">调试</el-button>
          <el-button size="small" @click="openEdit(row)">编辑</el-button>
          <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>

    <el-dialog v-model="dialogVisible" :title="editingId ? '编辑 HTTP 规则' : '新建 HTTP 规则'" width="720px">
      <el-form label-width="110px">
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="规则名称" required>
              <el-input v-model="form.name" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="方法" required>
              <el-select v-model="form.method" style="width: 100%">
                <el-option v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']" :key="m" :label="m" :value="m" />
              </el-select>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="路径" required>
          <el-input v-model="form.path" placeholder="/api/users/1 或 /api/users/**" />
          <div class="muted">支持 * 单段、** 多段、{id} 占位；请求示例：{{ exampleMockUrl(project?.code, form.path) }}</div>
        </el-form-item>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="状态码">
              <el-input-number v-model="form.statusCode" :min="100" :max="599" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="延迟(ms)">
              <el-input-number v-model="form.delayMs" :min="0" :max="60000" :step="100" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="8">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="-9999" :max="9999" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="环境" required>
              <el-select v-model="form.environmentId" placeholder="选择环境" style="width: 100%">
                <el-option v-for="env in environments" :key="env.id" :label="`${env.name} (${env.code})`" :value="env.id" />
              </el-select>
              <div class="muted">规则只在该环境生效；请求通过 X-Mock-Env: 编码 选择环境。</div>
            </el-form-item>
          </el-col>
          <el-col :span="6">
            <el-form-item label="启用">
              <el-switch v-model="form.enabled" />
            </el-form-item>
          </el-col>
          <el-col :span="6">
            <el-form-item label="Content-Type">
              <el-input v-model="form.contentType" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="12">
            <el-form-item label="Headers 匹配">
              <el-input v-model="headersText" type="textarea" :rows="3" placeholder='{"X-Debug":"1"}' />
              <div class="muted">值为 * 表示仅要求存在该 Header</div>
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="Query 匹配">
              <el-input v-model="queryText" type="textarea" :rows="3" placeholder='{"keyword":"mock"}' />
              <div class="muted">值为 * 表示仅要求存在该参数</div>
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="12">
          <el-col :span="8">
            <el-form-item label="Body 匹配">
              <el-select v-model="form.bodyMatchType" style="width: 100%">
                <el-option label="不匹配（NONE）" value="NONE" />
                <el-option label="完全相等（EXACT）" value="EXACT" />
                <el-option label="包含子串（CONTAINS）" value="CONTAINS" />
                <el-option label="JSON 子集（JSON）" value="JSON" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="16">
            <el-form-item label="Body 值">
              <el-input
                v-model="form.bodyMatchValue"
                type="textarea"
                :rows="3"
                class="mono"
                :disabled="form.bodyMatchType === 'NONE'"
                placeholder='EXACT / CONTAINS 填文本；JSON 填子集对象，如 {"user":{"name":"alice"}}'
              />
              <div class="muted">
                EXACT 按 UTF-8 原始字符串比较；CONTAINS 为子串；JSON 为子集（对象逐键、数组同长度同下标）。
              </div>
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="响应体">
          <el-input v-model="form.responseBody" type="textarea" :rows="5" class="mono" />
        </el-form-item>
        <el-form-item label="响应头">
          <div style="width: 100%">
            <div v-for="(row, index) in responseHeaderRows" :key="index" class="header-row">
              <el-input v-model="row.name" placeholder="Header 名称，如 Set-Cookie" style="width: 230px" />
              <el-input v-model="row.value" placeholder="Header 值" style="flex: 1" />
              <el-button text type="danger" @click="removeResponseHeaderRow(index)">删除</el-button>
            </div>
            <el-button size="small" plain @click="addResponseHeaderRow">添加响应头</el-button>
            <div class="muted" style="margin-top: 6px">
              同名头可添加多行（如多条 Set-Cookie）。禁止 Content-Length / Transfer-Encoding / Connection 等；
              Content-Type 以左侧字段为准；X-Mock-* 由平台管理并忽略。
            </div>
          </div>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.body-preview {
  display: inline-block;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}
.header-row {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}
</style>
