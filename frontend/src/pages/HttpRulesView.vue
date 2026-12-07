<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import axios from 'axios'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import { useProjectStore } from '../store/project'
import { listEnvironments } from '../api/projects'
import { backendBaseUrl, concreteMockPath, exampleMockUrl, mockBaseUrl } from '../utils/endpoint'
import {
  createHttpRule,
  deleteHttpRule,
  listHttpRules,
  updateHttpRule
} from '../api/httpRules'

const store = useProjectStore()
const route = useRoute()
const router = useRouter()

const rules = ref([])
const environments = ref([])
const loading = ref(false)
const saving = ref(false)
const drawerVisible = ref(false)
const editingId = ref(null)
const searchKeyword = ref('')
const selectedRules = ref([])
const baseline = ref('')
const testing = ref(false)
const testResult = ref(null)
const testBody = ref('')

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
const headerRows = ref([])
const queryRows = ref([])
const responseHeaderRows = ref([])

const project = computed(() => store.currentProject)
const currentEnvironment = computed(() => store.currentEnvironment)
const entryBase = computed(() => mockBaseUrl(project.value?.code))
const filteredRules = computed(() => {
  const environmentId = store.currentEnvironmentId
  const keyword = searchKeyword.value.trim().toLowerCase()
  return rules.value.filter((rule) => {
    if (environmentId && rule.environmentId !== environmentId) return false
    if (!keyword) return true
    return `${rule.name || ''} ${rule.path || ''} ${rule.method || ''}`.toLowerCase().includes(keyword)
  })
})

const drawerTitle = computed(() => {
  const action = editingId.value ? '编辑' : '新建'
  const scope = currentEnvironment.value
    ? `${project.value?.name || ''} / ${currentEnvironment.value.name} (${currentEnvironment.value.code})`
    : project.value?.name || ''
  return `${action} HTTP 规则 · ${scope}`
})

watch(
  () => [store.currentId, store.currentEnvironmentId],
  async ([id, environmentId]) => {
    rules.value = []
    if (!id) return
    if (!environments.value.length || environments.value.some((env) => env.id === environmentId) === false) {
      const { data } = await listEnvironments(id)
      environments.value = data
    }
    await loadRules()
    const editRuleId = Number(route.query.editRuleId)
    if (editRuleId) {
      const rule = rules.value.find((item) => item.id === editRuleId)
      if (rule) openEdit(rule)
    }
  },
  { immediate: true }
)

watch(
  () => route.query.editRuleId,
  (value) => {
    const id = Number(value)
    if (!id) return
    const rule = rules.value.find((item) => item.id === id)
    if (rule) openEdit(rule)
  }
)

const dirty = computed(() => drawerVisible.value && JSON.stringify(snapshot()) !== baseline.value)

function snapshot() {
  return {
    form: { ...form },
    headerRows: headerRows.value,
    queryRows: queryRows.value,
    responseHeaderRows: responseHeaderRows.value
  }
}

function markClean() {
  baseline.value = JSON.stringify(snapshot())
}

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

function rowsFromJson(json) {
  if (!json) return []
  try {
    const parsed = typeof json === 'string' ? JSON.parse(json) : json
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') return []
    return Object.entries(parsed).map(([name, value]) => ({ name, value: value ?? '' }))
  } catch (error) {
    return []
  }
}

function jsonFromRows(rows, label) {
  const result = {}
  for (const row of rows) {
    const name = (row.name || '').trim()
    if (!name) {
      if ((row.value || '').trim()) throw new Error(`${label}名称不能为空`)
      continue
    }
    result[name] = row.value ?? ''
  }
  return result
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

function addRow(rows) {
  rows.value.push({ name: '', value: '' })
}

function removeRow(rows, index) {
  rows.value.splice(index, 1)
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

function responseHeaderCount(rule) {
  const headers = rule.responseHeaders || {}
  return Object.values(headers).reduce(
    (total, values) => total + (Array.isArray(values) ? values.length : 1),
    0
  )
}

function bodyMatchError() {
  if (form.bodyMatchType !== 'JSON' || !form.bodyMatchValue.trim()) return ''
  try {
    JSON.parse(form.bodyMatchValue)
    return ''
  } catch (error) {
    return `Body 匹配 JSON 非法：${error.message}`
  }
}

const responseJsonError = computed(() => {
  const text = (form.responseBody || '').trim()
  if (!text || !(form.contentType || '').includes('json')) return ''
  try {
    JSON.parse(text)
    return ''
  } catch (error) {
    return `响应体 JSON 非法：${error.message}`
  }
})

const testBodyError = computed(() => {
  const text = (testBody.value || '').trim()
  if (!text || (!text.startsWith('{') && !text.startsWith('['))) return ''
  try {
    JSON.parse(text)
    return ''
  } catch (error) {
    return `测试请求体 JSON 非法：${error.message}`
  }
})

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
  headerRows.value = []
  queryRows.value = []
  responseHeaderRows.value = []
  testBody.value = ''
  testResult.value = null
  drawerVisible.value = true
  markClean()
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
  headerRows.value = rowsFromJson(rule.matchHeaders)
  queryRows.value = rowsFromJson(rule.matchQuery)
  responseHeaderRows.value = responseHeaderRowsOf(rule)
  testBody.value = rule.bodyMatchType === 'JSON' ? prettyJson(rule.bodyMatchValue) : (rule.bodyMatchValue || '')
  testResult.value = null
  drawerVisible.value = true
  markClean()
}

function prettyJson(text) {
  if (!text) return ''
  try {
    return JSON.stringify(JSON.parse(text), null, 2)
  } catch (error) {
    return text
  }
}

function buildPayload() {
  let matchHeaders
  let matchQuery
  let responseHeaders
  try {
    matchHeaders = Object.keys(jsonFromRows(headerRows.value, 'Headers 匹配')).length
      ? jsonFromRows(headerRows.value, 'Headers 匹配') : null
    matchQuery = Object.keys(jsonFromRows(queryRows.value, 'Query 匹配')).length
      ? jsonFromRows(queryRows.value, 'Query 匹配') : null
    responseHeaders = buildResponseHeaders()
  } catch (error) {
    throw error
  }
  return {
    ...form,
    bodyMatchValue: form.bodyMatchType === 'NONE' ? null : form.bodyMatchValue,
    matchHeaders,
    matchQuery,
    responseHeaders
  }
}

function validate() {
  if (!form.name || !form.path) return '请填写规则名称和路径'
  if (!form.environmentId) return '请选择环境；规则必须且只能属于一个环境'
  if (form.bodyMatchType !== 'NONE' && !(form.bodyMatchValue || '').trim()) return '请填写 Body 匹配内容'
  const bodyError = bodyMatchError()
  if (bodyError) return bodyError
  if (responseJsonError.value) return responseJsonError.value
  return ''
}

async function save(runAfter = false) {
  const error = validate()
  if (error) {
    ElMessage.warning(error)
    return
  }
  let payload
  try {
    payload = buildPayload()
  } catch (buildError) {
    ElMessage.error(buildError.message)
    return
  }
  saving.value = true
  try {
    const response = editingId.value
      ? await updateHttpRule(editingId.value, payload)
      : await createHttpRule(store.currentId, payload)
    editingId.value = response.data?.id || editingId.value
    await loadRules()
    markClean()
    if (form.environmentId && form.environmentId !== store.currentEnvironmentId) {
      store.selectEnvironment(form.environmentId)
    }
    ElMessage.success('保存成功')
    if (runAfter) {
      await runTest()
    } else {
      drawerVisible.value = false
    }
  } catch (saveError) {
    ElMessage.error(saveError.response?.data?.message || '保存失败')
  } finally {
    saving.value = false
  }
}

function requestClose(done) {
  if (!dirty.value) {
    done()
    return
  }
  ElMessageBox.confirm('当前修改尚未保存，确定关闭吗？', '放弃修改', { type: 'warning' })
    .then(done)
    .catch(() => {})
}

function resetEditor() {
  if (editingId.value) {
    const rule = rules.value.find((item) => item.id === editingId.value)
    if (rule) openEdit(rule)
  } else {
    openCreate()
  }
}

async function remove(rule) {
  await ElMessageBox.confirm(`确定删除规则「${rule.name}」吗？删除后可通过通知里的“撤销”恢复。`, '删除规则', { type: 'warning' })
  const payload = { ...rule }
  await deleteHttpRule(rule.id)
  await loadRules()
  const notification = ElNotification({
    title: '已删除规则',
    message: `${rule.name} 已删除，5 秒内可撤销`,
    type: 'success',
    duration: 5000,
    onClick: () => undoDelete(payload, notification)
  })
}

async function undoDelete(rule, notification) {
  try {
    await createHttpRule(store.currentId, {
      name: rule.name,
      path: rule.path,
      method: rule.method,
      matchHeaders: rule.matchHeaders ? JSON.parse(rule.matchHeaders) : null,
      matchQuery: rule.matchQuery ? JSON.parse(rule.matchQuery) : null,
      bodyMatchType: rule.bodyMatchType,
      bodyMatchValue: rule.bodyMatchValue,
      statusCode: rule.statusCode,
      contentType: rule.contentType,
      responseBody: rule.responseBody,
      responseHeaders: rule.responseHeaders,
      delayMs: rule.delayMs,
      priority: rule.priority,
      enabled: rule.enabled,
      environmentId: rule.environmentId
    })
    notification.close()
    await loadRules()
    ElMessage.success('已撤销删除')
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '撤销失败，请手动重建规则')
  }
}

async function toggleEnabled(rule) {
  // el-switch already updated row.enabled through v-model.
  const next = rule.enabled
  try {
    await updateHttpRule(rule.id, { ...rule, enabled: next })
    ElMessage.success(next ? '规则已启用' : '规则已停用')
  } catch (error) {
    rule.enabled = !next
    ElMessage.error(error.response?.data?.message || '切换启用状态失败')
  }
}

function onSelectionChange(rows) {
  selectedRules.value = rows
}

async function batchSetEnabled(enabled) {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定${enabled ? '启用' : '停用'}选中的 ${selectedRules.value.length} 条规则吗？`,
    '批量操作',
    { type: 'warning' }
  )
  for (const rule of selectedRules.value) {
    if (rule.enabled === enabled) continue
    await updateHttpRule(rule.id, { ...rule, enabled })
  }
  await loadRules()
  ElMessage.success('批量操作完成')
}

async function batchDelete() {
  if (!selectedRules.value.length) return
  await ElMessageBox.confirm(
    `确定删除选中的 ${selectedRules.value.length} 条规则吗？批量删除不支持撤销。`,
    '批量删除',
    { type: 'warning' }
  )
  for (const rule of selectedRules.value) {
    await deleteHttpRule(rule.id)
  }
  await loadRules()
  ElMessage.success('已批量删除')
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
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/debug`
      : '/debug',
    query: {
      method: rule.method === 'ANY' ? 'GET' : rule.method,
      path: rule.path,
      environment: envCode(rule.environmentId)
    }
  })
}

async function runTest() {
  if (!project.value) return
  if (testBodyError.value) {
    ElMessage.error(testBodyError.value)
    return
  }
  const path = concreteMockPath(form.path)
  const query = queryRows.value
    .filter((row) => row.name)
    .map((row) => `${encodeURIComponent(row.name)}=${encodeURIComponent(row.value ?? '')}`)
    .join('&')
  const headers = {}
  for (const row of headerRows.value) {
    if (row.name) headers[row.name] = row.value ?? ''
  }
  const environment = environments.value.find((env) => env.id === form.environmentId)
  if (environment?.code) headers['X-Mock-Env'] = environment.code
  if (testBody.value && !Object.keys(headers).some((key) => key.toLowerCase() === 'content-type')) {
    headers['Content-Type'] = form.contentType || 'application/json'
  }
  testing.value = true
  testResult.value = null
  const startedAt = performance.now()
  try {
    const result = await axios.request({
      url: `/mock/${project.value.code}${path}${query ? `?${query}` : ''}`,
      method: form.method === 'ANY' ? 'GET' : form.method,
      headers,
      data: testBody.value || undefined,
      validateStatus: () => true,
      transformResponse: [(data) => data]
    })
    testResult.value = {
      status: result.status,
      durationMs: Math.round(performance.now() - startedAt),
      headers: result.headers,
      body: result.data,
      traceId: result.headers['x-mock-trace-id'] || ''
    }
  } catch (error) {
    testResult.value = { status: 0, durationMs: Math.round(performance.now() - startedAt), body: error.message, headers: {} }
  } finally {
    testing.value = false
  }
}

const testPrettyBody = computed(() => {
  const body = testResult.value?.body
  if (!body) return ''
  try {
    return JSON.stringify(JSON.parse(body), null, 2)
  } catch (error) {
    return body
  }
})

function openTestLogs() {
  if (!testResult.value?.traceId) return
  router.push({
    path: route.meta.scoped
      ? `/p/${route.params.projectCode}/e/${route.params.envCode}/logs`
      : '/logs',
    query: { traceId: testResult.value.traceId }
  })
}

function methodTag(method) {
  const map = { GET: 'success', POST: 'primary', PUT: 'warning', DELETE: 'danger', PATCH: 'info' }
  return map[method] || 'info'
}

function testStatusType(code) {
  if (code >= 200 && code < 300) return 'success'
  if (code >= 400) return 'danger'
  return 'warning'
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <h2 class="page-title">
        HTTP Mock
        <small v-if="project">
          {{ project.name }} ({{ project.code }})
          <template v-if="currentEnvironment">/ {{ currentEnvironment.name }} ({{ currentEnvironment.code }})</template>
          · 入口 {{ entryBase }}/**
        </small>
      </h2>
      <div class="toolbar">
        <el-input v-model="searchKeyword" placeholder="搜索名称 / 路径 / 方法" clearable style="width: 210px" />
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

    <template v-if="project">
      <div class="batch-bar">
        <span class="muted">已选 {{ selectedRules.length }} 条</span>
        <el-button size="small" :disabled="!selectedRules.length" @click="batchSetEnabled(true)">批量启用</el-button>
        <el-button size="small" :disabled="!selectedRules.length" @click="batchSetEnabled(false)">批量停用</el-button>
        <el-button size="small" type="danger" plain :disabled="!selectedRules.length" @click="batchDelete">批量删除</el-button>
        <span class="muted">列表仅显示当前环境；切换顶部环境即切换规则集。</span>
      </div>

      <el-table :data="filteredRules" v-loading="loading" border @selection-change="onSelectionChange">
        <el-table-column type="selection" width="44" fixed="left" />
        <el-table-column prop="name" label="规则名称" min-width="150" fixed="left" show-overflow-tooltip />
        <el-table-column label="方法" width="84">
          <template #default="{ row }">
            <el-tag :type="methodTag(row.method)" size="small">{{ row.method }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="路径" min-width="180">
          <template #default="{ row }"><span class="mono">{{ row.path }}</span></template>
        </el-table-column>
        <el-table-column label="匹配条件" min-width="190">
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
        <el-table-column label="响应头" width="80">
          <template #default="{ row }"><span class="muted">{{ responseHeaderCount(row) }} 条</span></template>
        </el-table-column>
        <el-table-column prop="statusCode" label="状态码" width="76" />
        <el-table-column prop="priority" label="优先级" width="76" />
        <el-table-column label="启用" width="80">
          <template #default="{ row }">
            <el-switch v-model="row.enabled" size="small" @change="toggleEnabled(row)" />
          </template>
        </el-table-column>
        <el-table-column label="操作" width="286" fixed="right">
          <template #default="{ row }">
            <el-button size="small" @click="copyMockUrl(row)">复制地址</el-button>
            <el-button size="small" plain type="primary" @click="openDebug(row)">调试</el-button>
            <el-button size="small" @click="openEdit(row)">编辑</el-button>
            <el-button size="small" type="danger" plain @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </template>

    <el-drawer
      v-model="drawerVisible"
      :title="drawerTitle"
      size="900px"
      :before-close="requestClose"
    >
      <div class="editor-grid">
        <div class="editor-form">
          <el-form label-width="92px" label-position="top">
            <el-row :gutter="10">
              <el-col :span="14">
                <el-form-item label="规则名称" required>
                  <el-input v-model="form.name" />
                </el-form-item>
              </el-col>
              <el-col :span="10">
                <el-form-item label="方法" required>
                  <el-select v-model="form.method" style="width: 100%">
                    <el-option v-for="m in ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']" :key="m" :label="m" :value="m" />
                  </el-select>
                </el-form-item>
              </el-col>
            </el-row>
            <el-form-item label="路径" required>
              <el-input v-model="form.path" placeholder="/api/users/1 或 /api/users/**" />
              <div class="muted">支持 * 单段、** 多段、{id} 占位；示例：{{ exampleMockUrl(project?.code, form.path) }}</div>
            </el-form-item>
            <el-row :gutter="10">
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
            <el-row :gutter="10">
              <el-col :span="14">
                <el-form-item label="环境" required>
                  <el-select v-model="form.environmentId" placeholder="选择环境" style="width: 100%">
                    <el-option v-for="env in environments" :key="env.id" :label="`${env.name} (${env.code})`" :value="env.id" />
                  </el-select>
                </el-form-item>
              </el-col>
              <el-col :span="10">
                <el-form-item label="启用">
                  <el-switch v-model="form.enabled" />
                </el-form-item>
              </el-col>
            </el-row>

            <el-form-item label="Headers 匹配（键值行）">
              <div class="kv-editor">
                <div v-for="(row, index) in headerRows" :key="`h-${index}`" class="kv-row">
                  <el-input v-model="row.name" size="small" placeholder="Header 名" />
                  <el-input v-model="row.value" size="small" placeholder="值；* 表示只需存在" />
                  <el-button size="small" text type="danger" @click="removeRow(headerRows, index)">删除</el-button>
                </div>
                <el-button size="small" plain @click="addRow(headerRows)">+ 添加 Header 条件</el-button>
              </div>
            </el-form-item>

            <el-form-item label="Query 匹配（键值行）">
              <div class="kv-editor">
                <div v-for="(row, index) in queryRows" :key="`q-${index}`" class="kv-row">
                  <el-input v-model="row.name" size="small" placeholder="参数名" />
                  <el-input v-model="row.value" size="small" placeholder="值；* 表示只需存在" />
                  <el-button size="small" text type="danger" @click="removeRow(queryRows, index)">删除</el-button>
                </div>
                <el-button size="small" plain @click="addRow(queryRows)">+ 添加 Query 条件</el-button>
              </div>
            </el-form-item>

            <el-form-item label="Body 匹配">
              <el-select v-model="form.bodyMatchType" style="width: 100%">
                <el-option label="不匹配（NONE）" value="NONE" />
                <el-option label="完全相等（EXACT）" value="EXACT" />
                <el-option label="包含子串（CONTAINS）" value="CONTAINS" />
                <el-option label="JSON 子集（JSON）" value="JSON" />
              </el-select>
            </el-form-item>
            <el-form-item :error="bodyMatchError()">
              <el-input
                v-model="form.bodyMatchValue"
                type="textarea"
                :rows="4"
                class="mono"
                :disabled="form.bodyMatchType === 'NONE'"
                placeholder='EXACT / CONTAINS 填文本；JSON 填子集对象，如 {"user":{"name":"alice"}}'
              />
            </el-form-item>

            <el-form-item label="Content-Type">
              <el-input v-model="form.contentType" />
            </el-form-item>
            <el-form-item label="响应体" :error="responseJsonError">
              <el-input v-model="form.responseBody" type="textarea" :rows="6" class="mono" />
            </el-form-item>
            <el-form-item label="响应头">
              <div style="width: 100%">
                <div v-for="(row, index) in responseHeaderRows" :key="index" class="kv-row">
                  <el-input v-model="row.name" size="small" placeholder="Header 名称，如 Set-Cookie" />
                  <el-input v-model="row.value" size="small" placeholder="Header 值" />
                  <el-button size="small" text type="danger" @click="removeRow(responseHeaderRows, index)">删除</el-button>
                </div>
                <el-button size="small" plain @click="addRow(responseHeaderRows)">+ 添加响应头</el-button>
              </div>
            </el-form-item>
          </el-form>
        </div>

        <div class="editor-test">
          <el-card shadow="never">
            <div class="test-head">
              <b>试跑请求</b>
              <el-tag v-if="currentEnvironment" size="small" type="success">{{ currentEnvironment.code }}</el-tag>
            </div>
            <div class="muted" style="margin-bottom: 8px">
              {{ form.method }} {{ concreteMockPath(form.path) }}，自动带 X-Mock-Env。
            </div>
            <el-form label-position="top">
              <el-form-item label="测试请求体" :error="testBodyError">
                <el-input v-model="testBody" type="textarea" :rows="6" class="mono" placeholder="可选，JSON / 文本" />
              </el-form-item>
            </el-form>
            <div class="test-actions">
              <el-button type="primary" size="small" :loading="testing" :disabled="Boolean(testBodyError)" @click="runTest">
                发送测试请求
              </el-button>
              <el-button size="small" :loading="saving" @click="save(true)">保存并试跑</el-button>
            </div>
            <div v-if="testResult" class="test-result">
              <div class="toolbar">
                <el-tag :type="testStatusType(testResult.status)">{{ testResult.status }}</el-tag>
                <span class="muted">{{ testResult.durationMs }} ms</span>
                <el-button v-if="testResult.traceId" size="small" text type="primary" @click="openTestLogs">查看日志</el-button>
              </div>
              <div class="muted mono trace-line">{{ testResult.traceId || '无 trace' }}</div>
              <pre class="json-box small-box">{{ testPrettyBody || '(空响应体)' }}</pre>
            </div>
          </el-card>
        </div>
      </div>

      <template #footer>
        <span v-if="dirty" class="muted" style="margin-right: auto">有未保存修改</span>
        <el-button @click="requestClose(() => (drawerVisible = false))">关闭</el-button>
        <el-button @click="resetEditor">重置</el-button>
        <el-button :loading="saving" type="primary" @click="save(false)">保存</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.body-preview {
  display: inline-block;
  max-width: 160px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  vertical-align: bottom;
}

.batch-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.editor-grid {
  display: grid;
  grid-template-columns: minmax(0, 3fr) minmax(0, 2fr);
  gap: 18px;
  align-items: start;
}

.editor-form {
  min-width: 0;
}

.editor-test {
  position: sticky;
  top: 0;
}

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

.test-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.test-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.test-result {
  margin-top: 12px;
}

.trace-line {
  margin: 6px 0;
  word-break: break-all;
}

.small-box {
  max-height: 240px;
}

.el-drawer__footer {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
