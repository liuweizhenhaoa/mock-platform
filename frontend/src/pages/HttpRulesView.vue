<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { useProjectStore } from '../store/project'
import { listEnvironments } from '../api/projects'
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

const project = computed(() => store.currentProject)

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

function openCreate() {
  editingId.value = null
  Object.assign(form, {
    name: '',
    path: '/api/example',
    method: 'GET',
    statusCode: 200,
    contentType: 'application/json',
    responseBody: '{\n  "ok": true\n}',
    delayMs: 0,
    priority: 0,
    enabled: true,
    environmentId: environments.value[0]?.id ?? null
  })
  headersText.value = '{}'
  queryText.value = '{}'
  dialogVisible.value = true
}

function openEdit(rule) {
  editingId.value = rule.id
  Object.assign(form, {
    name: rule.name,
    path: rule.path,
    method: rule.method,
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
  dialogVisible.value = true
}

async function save() {
  if (!form.name || !form.path) {
    ElMessage.warning('请填写规则名称和路径')
    return
  }
  let matchHeaders
  let matchQuery
  try {
    matchHeaders = parseJsonObject(headersText.value, 'Headers 匹配')
    matchQuery = parseJsonObject(queryText.value, 'Query 匹配')
  } catch (error) {
    ElMessage.error(error.message)
    return
  }
  const payload = { ...form, matchHeaders, matchQuery }
  if (editingId.value) {
    await updateHttpRule(editingId.value, payload)
  } else {
    await createHttpRule(store.currentId, payload)
  }
  dialogVisible.value = false
  await loadRules()
  ElMessage.success('保存成功')
}

async function remove(rule) {
  await ElMessageBox.confirm(`确定删除规则「${rule.name}」吗？`, '删除规则', { type: 'warning' })
  await deleteHttpRule(rule.id)
  await loadRules()
  ElMessage.success('已删除')
}

async function copyMockUrl(rule) {
  const url = `${window.location.origin}/mock/${project.value.code}${rule.path}`
  try {
    await navigator.clipboard.writeText(url)
    ElMessage.success(`已复制：${url}`)
  } catch (error) {
    ElMessage.info(url)
  }
}

function openDebug(rule) {
  router.push({
    path: '/debug',
    query: { method: rule.method === 'ANY' ? 'GET' : rule.method, path: rule.path }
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
        <small v-if="project">项目 {{ project.code }} · 入口 /mock/{{ project.code }}/**</small>
      </h2>
      <div class="toolbar">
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

    <el-table v-if="project" :data="rules" v-loading="loading" border>
      <el-table-column prop="name" label="规则名称" min-width="160" show-overflow-tooltip />
      <el-table-column label="方法" width="90">
        <template #default="{ row }">
          <el-tag :type="methodTag(row.method)" size="small">{{ row.method }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="路径" min-width="200">
        <template #default="{ row }"><span class="mono">{{ row.path }}</span></template>
      </el-table-column>
      <el-table-column label="匹配条件" min-width="180">
        <template #default="{ row }">
          <div v-if="row.matchHeaders" class="muted mono">H: {{ row.matchHeaders }}</div>
          <div v-if="row.matchQuery" class="muted mono">Q: {{ row.matchQuery }}</div>
          <span v-if="!row.matchHeaders && !row.matchQuery" class="muted">仅路径 / 方法</span>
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
      <el-table-column label="操作" width="280">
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
          <div class="muted">支持 * 单段、** 多段、{id} 占位；请求地址为 /mock/{{ project?.code }}{{ form.path }}</div>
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
            <el-form-item label="环境">
              <el-select v-model="form.environmentId" clearable placeholder="不限" style="width: 100%">
                <el-option v-for="env in environments" :key="env.id" :label="`${env.name} (${env.code})`" :value="env.id" />
              </el-select>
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
        <el-form-item label="响应体">
          <el-input v-model="form.responseBody" type="textarea" :rows="6" class="mono" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
