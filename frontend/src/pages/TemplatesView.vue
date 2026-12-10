<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from '../element'
import { useAuthStore } from '../store/auth'
import { useProjectStore } from '../store/project'
import { describeApiError } from '../api/client'
import {
  createRuleTemplate,
  deleteRuleTemplate,
  dryRunRuleTemplateImport,
  executeRuleTemplateImport,
  exportRuleTemplates,
  listRuleTemplates,
  listRuleTemplateVersions,
  updateRuleTemplate
} from '../api/templates'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import TableToolbar from '../components/ui/TableToolbar.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const store = useProjectStore()
const project = computed(() => store.currentProject)
const isAdmin = computed(() => (auth.user?.roles || []).includes('ROLE_ADMIN'))

const templates = ref([])
const loading = ref(false)
const loadError = ref('')
const activeType = ref('HTTP')
const keyword = ref('')

const filtered = computed(() => {
  const key = keyword.value.trim().toLowerCase()
  return templates.value.filter((item) => {
    if (item.resourceType !== activeType.value) return false
    if (!key) return true
    return `${item.name} ${item.payload}`.toLowerCase().includes(key)
  })
})
const typeCounts = computed(() => ({
  HTTP: templates.value.filter((item) => item.resourceType === 'HTTP').length,
  METHOD: templates.value.filter((item) => item.resourceType === 'METHOD').length
}))

const editorVisible = ref(false)
const editing = ref(null)
const saving = ref(false)
const form = reactive({ name: '', resourceType: 'HTTP', payload: '' })
const errors = reactive({ name: '', payload: '' })

const versionVisible = ref(false)
const versionTarget = ref(null)
const versions = ref([])
const versionLoading = ref(false)
const versionPreview = ref(null)

const importInput = ref(null)
const importVisible = ref(false)
const importLoading = ref(false)
const importFile = ref(null)
const importPreview = ref(null)
const importErrors = ref([])
const importMode = ref('merge')
const importResult = ref(null)

const HTTP_EXAMPLE = {
  name: '订单查询',
  path: '/orders/{id}',
  method: 'GET',
  matchHeaders: {},
  matchQuery: {},
  bodyMatchType: 'NONE',
  bodyMatchValue: '',
  responseHeaders: {},
  statusCode: 200,
  contentType: 'application/json',
  responseBody: '{\n  "id": 1,\n  "status": "PAID"\n}',
  delayMs: 0,
  priority: 0
}
const METHOD_EXAMPLE = {
  className: 'com.example.DemoService',
  methodName: 'findOrder',
  argMatchType: 'NONE',
  argMatchValue: null,
  returnJson: '{"ok":true}',
  priority: 0
}

watch(
  () => store.currentId,
  async (id) => {
    templates.value = []
    loadError.value = ''
    if (!id) return
    await load()
  },
  { immediate: true }
)

async function load() {
  if (!store.currentId) return
  loading.value = true
  loadError.value = ''
  try {
    const { data } = await listRuleTemplates(store.currentId)
    templates.value = data || []
  } catch (error) {
    templates.value = []
    loadError.value = describeApiError(error, '规则模板加载失败')
  } finally {
    loading.value = false
  }
}

function pretty(payload) {
  try {
    return JSON.stringify(JSON.parse(payload), null, 2)
  } catch (error) {
    return payload || ''
  }
}

function preview(row) {
  try {
    const payload = JSON.parse(row.payload)
    if (row.resourceType === 'HTTP') {
      return `${payload.method || 'GET'} ${payload.path || '/'}`
    }
    return `${payload.className || '?'}#${payload.methodName || '?'}`
  } catch (error) {
    return '内容不是合法 JSON'
  }
}

function typeTag(type) {
  return type === 'HTTP' ? 'success' : 'warning'
}

function typeLabel(type) {
  return type === 'HTTP' ? 'HTTP' : '方法'
}

function formatTime(value) {
  if (!value) return '-'
  return new Date(value).toLocaleString()
}

function openCreate() {
  editing.value = null
  form.resourceType = activeType.value
  form.name = ''
  form.payload = pretty(JSON.stringify(exampleFor(form.resourceType)))
  errors.name = ''
  errors.payload = ''
  editorVisible.value = true
}

function openEdit(row) {
  editing.value = row
  form.resourceType = row.resourceType
  form.name = row.name
  form.payload = pretty(row.payload)
  errors.name = ''
  errors.payload = ''
  editorVisible.value = true
}

function exampleFor(type) {
  return type === 'METHOD' ? METHOD_EXAMPLE : HTTP_EXAMPLE
}

function loadExample() {
  form.payload = pretty(JSON.stringify(exampleFor(form.resourceType)))
  errors.payload = ''
}

async function saveTemplate() {
  errors.name = form.name.trim() ? '' : '请填写模板名称'
  let payload
  try {
    const parsed = JSON.parse(form.payload)
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') {
      errors.payload = '模板内容必须是 JSON 对象'
      return
    }
    payload = JSON.stringify(parsed)
    errors.payload = ''
  } catch (error) {
    errors.payload = '模板内容不是合法 JSON'
    return
  }
  if (errors.name || errors.payload) return
  saving.value = true
  try {
    if (editing.value) {
      await updateRuleTemplate(store.currentId, editing.value.id, {
        name: form.name.trim(),
        resourceType: form.resourceType,
        payload
      })
      ElMessage.success('模板已更新，并保留历史版本')
    } else {
      await createRuleTemplate(store.currentId, {
        name: form.name.trim(),
        resourceType: form.resourceType,
        payload
      })
      ElMessage.success('模板已创建')
    }
    editorVisible.value = false
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板保存失败'))
  } finally {
    saving.value = false
  }
}

async function removeTemplate(row) {
  try {
    await ElMessageBox.confirm(`删除模板「${row.name}」？已创建或已应用的规则不会受影响。`, '删除模板', {
      type: 'warning'
    })
  } catch (error) {
    return
  }
  try {
    await deleteRuleTemplate(store.currentId, row.id)
    ElMessage.success('模板已删除')
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板删除失败'))
  }
}

async function openVersions(row) {
  versionTarget.value = row
  versions.value = []
  versionPreview.value = null
  versionVisible.value = true
  versionLoading.value = true
  try {
    const { data } = await listRuleTemplateVersions(store.currentId, row.id)
    versions.value = data || []
  } catch (error) {
    versions.value = []
  } finally {
    versionLoading.value = false
  }
}

function applyTemplate(row) {
  const section = row.resourceType === 'HTTP' ? 'http-rules' : 'method-rules'
  router.push({
    path: sectionPath(section),
    query: {
      new: '1',
      templateId: row.id,
      returnTo: route.fullPath
    }
  })
}

function sectionPath(section) {
  return route.meta.scoped
    ? `/p/${route.params.projectCode}/e/${route.params.envCode}/${section}`
    : `/${section}`
}

async function exportTemplates() {
  try {
    const response = await exportRuleTemplates(store.currentId)
    const data = response.data
    const blob = data instanceof Blob ? data : new Blob([data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `mock-templates-${project.value?.code || 'project'}.json`
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    ElMessage.success(`已导出 ${templates.value.length} 个模板`)
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板包导出失败'))
  }
}

function pickImportFile() {
  importInput.value?.click()
}

async function onImportFile(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) return
  importFile.value = file
  importPreview.value = null
  importResult.value = null
  importErrors.value = []
  importMode.value = 'merge'
  importLoading.value = true
  try {
    const { data } = await dryRunRuleTemplateImport(store.currentId, file)
    importPreview.value = data
    importMode.value = data.update > 0 ? 'merge' : 'copy'
    importVisible.value = true
  } catch (error) {
    importErrors.value = error.response?.data?.errors || []
    if (!importErrors.value.length) {
      importErrors.value = [{ file: '-', message: describeApiError(error, '模板包校验失败') }]
    }
    importVisible.value = true
  } finally {
    importLoading.value = false
  }
}

async function runImport() {
  if (!importFile.value || !importPreview.value) return
  importLoading.value = true
  importErrors.value = []
  try {
    const { data } = await executeRuleTemplateImport(
      store.currentId, importFile.value, importMode.value)
    importResult.value = data
    importPreview.value = null
    await load()
  } catch (error) {
    importErrors.value = error.response?.data?.errors || []
    if (!importErrors.value.length) {
      importErrors.value = [{ file: '-', message: describeApiError(error, '模板包导入失败') }]
    }
  } finally {
    importLoading.value = false
  }
}

function closeImport() {
  importVisible.value = false
  importPreview.value = null
  importResult.value = null
  importErrors.value = []
  importFile.value = null
}
</script>

<template>
  <div class="page">
    <PageHeader
      title="规则模板"
      subtitle="项目内共享的 HTTP / 方法规则模板：统一维护、版本回看、整包迁移，应用后仍需选择环境并保存。"
    >
      <template #actions>
        <el-button v-if="isAdmin" :disabled="!store.currentId" :loading="importLoading" @click="pickImportFile">导入模板包</el-button>
        <el-button v-if="isAdmin" :disabled="!store.currentId" @click="exportTemplates">导出模板包</el-button>
        <el-button type="primary" :disabled="!store.currentId" @click="openCreate">新建模板</el-button>
        <input
          ref="importInput"
          type="file"
          accept=".json,application/json"
          style="display: none"
          @change="onImportFile"
        />
      </template>
    </PageHeader>

    <div class="data-panel">
      <TableToolbar>
        <template #left>
          <el-radio-group v-model="activeType" size="small">
            <el-radio-button value="HTTP">
              HTTP <span class="type-count">{{ typeCounts.HTTP }}</span>
            </el-radio-button>
            <el-radio-button value="METHOD">
              方法 <span class="type-count">{{ typeCounts.METHOD }}</span>
            </el-radio-button>
          </el-radio-group>
          <el-input
            v-model="keyword"
            clearable
            size="small"
            placeholder="搜索模板名称或内容"
            class="search-input"
          />
        </template>
        <template #right>
          <el-button size="small" @click="load">刷新</el-button>
        </template>
      </TableToolbar>

      <div v-if="loadError" class="panel-body">
        <ErrorState title="规则模板加载失败" :message="loadError" @retry="load" />
      </div>
      <div v-else-if="loading && !templates.length" class="panel-body">
        <LoadingSkeleton :rows="5" />
      </div>
      <EmptyState
        v-else-if="!filtered.length"
        plain
        :title="keyword ? '没有匹配的模板' : `还没有 ${typeLabel(activeType)} 模板`"
        :description="keyword
          ? '换一个关键词，或清空搜索后查看全部模板。'
          : '在规则编辑器里点「存为模板」，或在这里直接新建一个 JSON 模板。'"
      >
        <template #actions>
          <el-button v-if="keyword" @click="keyword = ''">清空搜索</el-button>
          <el-button v-else type="primary" @click="openCreate">新建模板</el-button>
        </template>
      </EmptyState>
      <template v-else>
        <el-table :data="filtered" v-loading="loading">
          <el-table-column label="模板" min-width="250">
            <template #default="{ row }">
              <div class="template-name">
                <span>{{ row.name }}</span>
                <PtBadge :type="typeTag(row.resourceType)">
                  {{ typeLabel(row.resourceType) }}
                </PtBadge>
              </div>
              <div class="mono muted template-preview">{{ preview(row) }}</div>
            </template>
          </el-table-column>
          <el-table-column label="内容" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">
              <span class="mono muted">{{ row.payload }}</span>
            </template>
          </el-table-column>
          <el-table-column label="创建时间" width="170">
            <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="228" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="applyTemplate(row)">新建规则</el-button>
              <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
              <el-button link type="primary" size="small" @click="openVersions(row)">版本</el-button>
              <el-button link type="danger" size="small" @click="removeTemplate(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </template>
    </div>

    <el-dialog v-model="editorVisible" :title="editing ? '编辑模板' : '新建模板'" width="680px">
      <el-form label-position="top" @submit.prevent>
        <el-row :gutter="12">
          <el-col :span="10">
            <el-form-item label="模板类型" required>
              <el-select v-model="form.resourceType" :disabled="Boolean(editing)" style="width: 100%">
                <el-option label="HTTP 规则" value="HTTP" />
                <el-option label="方法规则" value="METHOD" />
              </el-select>
            </el-form-item>
          </el-col>
          <el-col :span="14">
            <el-form-item label="模板名称" required :error="errors.name">
              <el-input v-model="form.name" maxlength="128" show-word-limit @input="errors.name = ''" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="模板内容（JSON）" required :error="errors.payload">
          <div class="payload-toolbar">
            <span class="muted">保存路径 / 方法 / 匹配条件 / 返回值等字段；不要包含环境和有效期。</span>
            <el-button size="small" link type="primary" @click="loadExample">载入示例</el-button>
          </div>
          <el-input
            v-model="form.payload"
            type="textarea"
            :rows="16"
            spellcheck="false"
            class="mono"
            @input="errors.payload = ''"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editorVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="saveTemplate">
          {{ editing ? '保存模板' : '创建模板' }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="versionVisible"
      :title="`版本历史 · ${versionTarget?.name || '模板'}`"
      width="720px"
    >
      <el-table :data="versions" v-loading="versionLoading" size="small" border max-height="340">
        <el-table-column label="版本" width="70">
          <template #default="{ row }">v{{ row.versionNumber }}</template>
        </el-table-column>
        <el-table-column prop="summary" label="变更摘要" min-width="170" show-overflow-tooltip />
        <el-table-column prop="actor" label="操作人" width="110" show-overflow-tooltip />
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="76">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="versionPreview = row">查看</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="versionPreview" class="version-preview">
        <div class="muted" style="margin: 10px 0 6px">
          v{{ versionPreview.versionNumber }} · {{ versionPreview.summary }}
        </div>
        <pre class="json-box small-box">{{ pretty(versionPreview.payload) }}</pre>
      </div>
      <el-empty v-if="!versionLoading && !versions.length" description="暂无版本记录" :image-size="60" />
    </el-dialog>

    <el-dialog v-model="importVisible" title="导入模板包" width="640px" @closed="closeImport">
      <el-alert
        v-if="importErrors.length"
        type="error"
        :closable="false"
        title="模板包校验失败，整包未写入"
        style="margin-bottom: 12px"
      >
        <div v-for="(item, index) in importErrors" :key="index" class="import-error">
          {{ item.file || item.rule || '-' }}：{{ item.message }}
        </div>
      </el-alert>
      <template v-if="importPreview">
        <el-descriptions :column="3" border size="small" style="margin-bottom: 12px">
          <el-descriptions-item label="模板总数">{{ importPreview.total }}</el-descriptions-item>
          <el-descriptions-item label="新增">{{ importPreview.create }}</el-descriptions-item>
          <el-descriptions-item label="同名">{{ importPreview.update }}</el-descriptions-item>
        </el-descriptions>
        <el-alert
          v-if="importPreview.update > 0"
          type="warning"
          :closable="false"
          title="存在同名模板：合并会覆盖内容并生成新版本，副本会改名创建，原模板保持不变。"
          style="margin-bottom: 10px"
        />
        <el-radio-group v-model="importMode" :disabled="importPreview.update === 0">
          <el-radio value="merge">合并（覆盖同名，保留旧版本）</el-radio>
          <el-radio value="copy">副本（同名自动改名）</el-radio>
        </el-radio-group>
        <ul v-if="importPreview.conflicts?.length" class="conflict-list">
          <li v-for="(item, index) in importPreview.conflicts" :key="index">{{ item }}</li>
        </ul>
      </template>
      <template v-if="importResult">
        <el-alert type="success" :closable="false" title="导入完成" style="margin-bottom: 10px" />
        <div class="muted">新增 {{ importResult.created }}，覆盖 {{ importResult.updated }}。</div>
        <ul class="conflict-list">
          <li v-for="(item, index) in importResult.notes" :key="index">{{ item }}</li>
        </ul>
      </template>
      <template #footer>
        <el-button @click="importVisible = false">{{ importResult ? '完成' : '取消' }}</el-button>
        <el-button v-if="importPreview" type="primary" :loading="importLoading" @click="runImport">
          确认导入
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.search-input {
  width: 240px;
}

.type-count {
  margin-left: 4px;
  opacity: .72;
  font-variant-numeric: tabular-nums;
}

.template-name {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  font-weight: 600;
}

.template-preview {
  margin-top: 3px;
  font-size: 12px;
}

.payload-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-2);
  width: 100%;
  margin-bottom: var(--pt-space-2);
}

.import-error {
  font-size: 12px;
  line-height: 1.6;
}

.conflict-list {
  margin: 10px 0 0;
  padding-left: 18px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.version-preview :deep(.json-box) {
  max-height: 300px;
  overflow: auto;
}

@media (max-width: 900px) {
  .search-input {
    width: 100%;
  }
}
</style>