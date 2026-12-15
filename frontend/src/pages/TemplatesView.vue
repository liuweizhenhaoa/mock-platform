<script setup>
import { computed, nextTick, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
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
import { useListSelection } from '../composables/useListSelection'
import { useJsonFormat } from '../composables/useJsonFormat'
import { formatDateTime } from '../utils/time'
import { filterChangeHidesEditing, templateMatchesFilter } from '../utils/templateFilter'
import PageHeader from '../components/ui/PageHeader.vue'
import PtBadge from '../components/ui/PtBadge.vue'
import PtIcon from '../components/ui/PtIcon.vue'
import EmptyState from '../components/ui/EmptyState.vue'
import ErrorState from '../components/ui/ErrorState.vue'
import LoadingSkeleton from '../components/ui/LoadingSkeleton.vue'
import EditableTitle from '../components/ui/EditableTitle.vue'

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

const filtered = computed(() =>
  templates.value.filter((item) => templateMatchesFilter(item, activeType.value, keyword.value))
)
const typeCounts = computed(() => ({
  HTTP: templates.value.filter((item) => item.resourceType === 'HTTP').length,
  METHOD: templates.value.filter((item) => item.resourceType === 'METHOD').length
}))

const editing = ref(null)
const editForm = reactive({ name: '', resourceType: 'HTTP', payload: '' })
const editErrors = reactive({ name: '', payload: '' })
const saving = ref(false)

const versions = ref([])
const versionLoading = ref(false)
const versionPreview = ref(null)

// 新建与导入同样使用右侧面板，避免弹窗与右侧编辑态并存。
const editorVisible = ref(false)
const createForm = reactive({ name: '', resourceType: 'HTTP', payload: '' })
const createErrors = reactive({ name: '', payload: '' })
const createBaseline = ref('')

function createSnapshot() {
  return JSON.stringify({
    name: createForm.name,
    resourceType: createForm.resourceType,
    payload: createForm.payload
  })
}
function markCreateClean() {
  createBaseline.value = createSnapshot()
}
const createDirty = computed(() =>
  editorVisible.value && createBaseline.value !== '' && createSnapshot() !== createBaseline.value
)

const jsonFormat = useJsonFormat()
const editPayloadJson = jsonFormat.bind(
  () => editForm.payload,
  (text) => { editForm.payload = text },
  '模板内容'
)
const createPayloadJson = jsonFormat.bind(
  () => createForm.payload,
  (text) => { createForm.payload = text },
  '模板内容'
)

const HTTP_METHODS = ['GET', 'POST', 'PUT', 'DELETE', 'PATCH', 'HEAD', 'OPTIONS', 'ANY']
const editAdvancedOpen = ref([])
const createAdvancedOpen = ref([])

function parsePayloadObject(raw) {
  try {
    const parsed = JSON.parse(raw)
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') return null
    return parsed
  } catch (error) {
    return null
  }
}

const editPayloadObject = computed(() => parsePayloadObject(editForm.payload))
const createPayloadObject = computed(() => parsePayloadObject(createForm.payload))

function patchPayload(target, errors, patch) {
  const current = parsePayloadObject(target.payload)
  if (!current) return
  Object.assign(current, patch)
  target.payload = pretty(JSON.stringify(current))
  errors.payload = ''
}

function patchEditPayload(patch) {
  patchPayload(editForm, editErrors, patch)
}

function patchCreatePayload(patch) {
  patchPayload(createForm, createErrors, patch)
}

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

const dirty = computed(() => {
  if (!editing.value) return false
  return editForm.name !== editing.value.name
    || editForm.payload !== pretty(editing.value.payload)
    || editForm.resourceType !== editing.value.resourceType
})

const selection = useListSelection({
  items: filtered,
  getId: (item) => item.id,
  param: 'id',
  fallback: false,
  onSelect: (row) => openEditor(row),
  onClear: () => resetEditor()
})
const { selectedId } = selection

// A filter or type switch can leave the selection pointing at a hidden template.
// Clear both the editor and the URL-backed selection so returning to the list
// never leaves a highlighted row whose editor can no longer be opened.
watch(
  () => selection.selected.value,
  (row) => {
    if (row) return
    if (!editing.value && selectedId.value === null) return
    selection.clear({ history: 'replace' })
  }
)

watch(
  () => store.currentId,
  async (id) => {
    templates.value = []
    loadError.value = ''
    resetEditor()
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
  return formatDateTime(value)
}

function openEditor(row) {
  if (!row) return
  editing.value = row
  editForm.name = row.name
  editForm.resourceType = row.resourceType
  editForm.payload = pretty(row.payload)
  editErrors.name = ''
  editErrors.payload = ''
  editAdvancedOpen.value = []
  loadVersions(row)
}

function resetEditor() {
  editing.value = null
  editForm.name = ''
  editForm.payload = ''
  editErrors.name = ''
  editErrors.payload = ''
  versions.value = []
  versionPreview.value = null
  versionLoading.value = false
}

let confirmingDiscard = false

async function confirmUnsaved(isDirty, message, confirmButtonText = '放弃修改') {
  if (!isDirty) return true
  if (confirmingDiscard) return false
  confirmingDiscard = true
  try {
    await ElMessageBox.confirm(message, '未保存的修改', {
      type: 'warning',
      confirmButtonText,
      cancelButtonText: '继续编辑'
    })
    return true
  } catch (error) {
    return false
  } finally {
    confirmingDiscard = false
  }
}

async function confirmDiscard(message, confirmButtonText = '放弃修改') {
  return confirmUnsaved(dirty.value, message, confirmButtonText)
}

function handleBeforeUnload(event) {
  if (!dirty.value && !createDirty.value) return
  event.preventDefault()
  event.returnValue = ''
}

if (typeof window !== 'undefined') {
  window.addEventListener('beforeunload', handleBeforeUnload)
}

onBeforeUnmount(() => {
  if (typeof window !== 'undefined') {
    window.removeEventListener('beforeunload', handleBeforeUnload)
  }
})

onBeforeRouteLeave(async () => {
  if (!dirty.value && !createDirty.value) return true
  const message = createDirty.value
    ? '新建模板有未保存的修改，离开后将丢弃这些内容。'
    : '当前模板有未保存的修改，离开后将丢弃这些内容。'
  return confirmUnsaved(true, message)
})

async function handleKeywordChange(nextValue) {
  const next = nextValue ?? ''
  if (next === keyword.value) return
  if (filterChangeHidesEditing({
    editing: editing.value,
    dirty: dirty.value,
    nextType: activeType.value,
    nextKeyword: next
  })) {
    if (!(await confirmDiscard('当前模板有未保存的修改，修改搜索条件后将丢弃。', '放弃并搜索'))) return
  }
  keyword.value = next
}

async function handleTypeChange(nextType) {
  if (!nextType || nextType === activeType.value) return
  if (filterChangeHidesEditing({
    editing: editing.value,
    dirty: dirty.value,
    nextType,
    nextKeyword: keyword.value
  })) {
    if (!(await confirmDiscard('当前模板有未保存的修改，切换类型后将丢弃。', '放弃并切换'))) return
  }
  activeType.value = nextType
}

async function selectTemplate(row) {
  if (!row) return
  const sameSelection = String(selectedId.value) === String(row.id)
  if (sameSelection && editing.value?.id === row.id) return
  if (!(await confirmDiscard('当前模板有未保存的修改，切换后将丢弃。', '放弃并切换'))) return
  if (sameSelection) {
    openEditor(row)
  } else {
    selection.select(row)
  }
}

async function closeDetail() {
  if (!(await confirmDiscard('当前模板有未保存的修改，关闭后将丢弃。'))) return
  selection.clear()
}

async function closeRightPanel() {
  if (importVisible.value) {
    closeImport()
    return
  }
  if (editorVisible.value) {
    await cancelCreate()
    return
  }
  await closeDetail()
}

function handleKeydown(event) {
  if (event.key === 'Escape') {
    if (importVisible.value || editorVisible.value || dirty.value || editing.value) {
      // Keep this Escape from also reaching the document-level Escape handler
      // that the confirmation MessageBox registers when it opens.
      event.preventDefault()
      event.stopPropagation()
      closeRightPanel()
    }
    return
  }
  if ((dirty.value || createDirty.value) && (event.key === 'ArrowUp' || event.key === 'ArrowDown')) return
  if (editorVisible.value || importVisible.value) return
  selection.onKeydown(event)
}

async function copyPayload() {
  try {
    await navigator.clipboard.writeText(editForm.payload)
    ElMessage.success('模板 JSON 已复制')
  } catch (error) {
    ElMessage.error('复制失败，请手动选择内容')
  }
}

async function openCreate() {
  if (!(await confirmDiscard('当前模板有未保存的修改，新建将关闭当前编辑。', '放弃并新建'))) return
  if (editing.value || selection.selectedId.value !== null) selection.clear({ notify: false })
  resetEditor()
  createForm.resourceType = activeType.value
  createForm.name = ''
  createForm.payload = pretty(JSON.stringify(exampleFor(createForm.resourceType)))
  createErrors.name = ''
  createErrors.payload = ''
  createAdvancedOpen.value = []
  markCreateClean()
  editorVisible.value = true
}

async function handleCreateTypeChange(type) {
  if (!type || type === createForm.resourceType) return
  const previous = createForm.resourceType
  const wasDirty = createDirty.value
  createForm.resourceType = type
  if (wasDirty && !(await confirmUnsaved(
    true, '切换模板类型会载入对应示例并覆盖当前内容。', '切换并覆盖'))) {
    createForm.resourceType = previous
    return
  }
  createForm.payload = pretty(JSON.stringify(exampleFor(type)))
  createErrors.payload = ''
  markCreateClean()
}

function exampleFor(type) {
  return type === 'METHOD' ? METHOD_EXAMPLE : HTTP_EXAMPLE
}

async function loadExample() {
  const next = pretty(JSON.stringify(exampleFor(createForm.resourceType)))
  if (next === createForm.payload) {
    createErrors.payload = ''
    return
  }
  if (createDirty.value && !(await confirmUnsaved(
    true, '当前内容已修改，载入示例将覆盖这些修改。', '覆盖内容'))) return
  createForm.payload = next
  createErrors.payload = ''
}

async function loadEditExample() {
  const next = pretty(JSON.stringify(exampleFor(editForm.resourceType)))
  if (next === editForm.payload) {
    editErrors.payload = ''
    return
  }
  if (dirty.value && !(await confirmUnsaved(
    true, '当前模板内容已修改，载入示例将覆盖这些修改。', '覆盖内容'))) return
  editForm.payload = next
  editErrors.payload = ''
}

async function confirmCreateDiscard() {
  if (!createDirty.value) return true
  return confirmUnsaved(true, '新建模板有未保存的修改，关闭后将丢弃。')
}

async function cancelCreate() {
  if (!(await confirmCreateDiscard())) return
  editorVisible.value = false
}

function handleCreateClose(done) {
  if (!createDirty.value) {
    done()
    return
  }
  confirmCreateDiscard().then((closed) => {
    if (closed) done()
  })
}

function readPayload(raw, targetErrors) {
  try {
    const parsed = JSON.parse(raw)
    if (!parsed || Array.isArray(parsed) || typeof parsed !== 'object') {
      targetErrors.payload = '模板内容必须是 JSON 对象'
      return null
    }
    targetErrors.payload = ''
    return JSON.stringify(parsed)
  } catch (error) {
    targetErrors.payload = '模板内容不是合法 JSON'
    return null
  }
}

async function saveTemplate() {
  createErrors.name = createForm.name.trim() ? '' : '请填写模板名称'
  const payload = readPayload(createForm.payload, createErrors)
  if (createErrors.name || !payload) return
  saving.value = true
  try {
    const { data } = await createRuleTemplate(store.currentId, {
      name: createForm.name.trim(),
      resourceType: createForm.resourceType,
      payload
    })
    editorVisible.value = false
    createBaseline.value = ''
    activeType.value = createForm.resourceType
    ElMessage.success('模板已创建，已打开右侧编辑')
    await load()
    await nextTick()
    const created = templates.value.find((item) => item.id === data?.id)
    if (created) {
      selection.select(created, { history: 'replace' })
    } else {
      selection.sync()
    }
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板保存失败'))
  } finally {
    saving.value = false
  }
}

async function saveEdit() {
  if (!editing.value) return
  editErrors.name = editForm.name.trim() ? '' : '请填写模板名称'
  const payload = readPayload(editForm.payload, editErrors)
  if (editErrors.name || !payload) return
  saving.value = true
  try {
    const id = editing.value.id
    await updateRuleTemplate(store.currentId, id, {
      name: editForm.name.trim(),
      resourceType: editForm.resourceType,
      payload
    })
    ElMessage.success('模板已更新，并保留历史版本')
    await load()
    const row = templates.value.find((item) => item.id === id)
    if (row) openEditor(row)
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板保存失败'))
  } finally {
    saving.value = false
  }
}

async function removeTemplate(row) {
  if (!row) return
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
    if (editing.value?.id === row.id) resetEditor()
    await load()
  } catch (error) {
    ElMessage.error(describeApiError(error, '模板删除失败'))
  }
}

async function loadVersions(row) {
  versionPreview.value = null
  versions.value = []
  if (!row || !store.currentId) return
  versionLoading.value = true
  const targetId = row.id
  try {
    const { data } = await listRuleTemplateVersions(store.currentId, targetId)
    if (editing.value?.id === targetId) versions.value = data || []
  } catch (error) {
    if (editing.value?.id === targetId) versions.value = []
  } finally {
    if (editing.value?.id === targetId) versionLoading.value = false
  }
}

function applyTemplate(row) {
  if (!row) return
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
        <el-button :type="(editing || editorVisible || importVisible) ? 'default' : 'primary'" :disabled="!store.currentId" @click="openCreate">新建模板</el-button>
        <input
          ref="importInput"
          type="file"
          accept=".json,application/json"
          style="display: none"
          @change="onImportFile"
        />
      </template>
    </PageHeader>

    <div
      class="md-layout templates-layout"
      :class="{ 'has-selection': Boolean(editing) || editorVisible || importVisible }"
      @keydown="handleKeydown"
    >
      <aside class="md-list-panel">
        <div class="md-list-head">
          <div class="md-list-title">
            <span>模板</span>
            <small>{{ filtered.length }} / {{ typeCounts[activeType] }}</small>
          </div>
          <el-radio-group
            :model-value="activeType"
            size="small"
            class="type-switch"
            @update:model-value="handleTypeChange"
          >
            <el-radio-button value="HTTP">
              HTTP <span class="type-count">{{ typeCounts.HTTP }}</span>
            </el-radio-button>
            <el-radio-button value="METHOD">
              方法 <span class="type-count">{{ typeCounts.METHOD }}</span>
            </el-radio-button>
          </el-radio-group>
          <el-input
            :model-value="keyword"
            clearable
            size="small"
            placeholder="搜索模板名称或内容"
            class="md-list-search"
            @update:model-value="handleKeywordChange"
          />
        </div>

        <div class="md-list-scroll">
          <LoadingSkeleton v-if="loading && !templates.length" :rows="5" />
          <ErrorState v-else-if="loadError" title="规则模板加载失败" :message="loadError" @retry="load" />
          <EmptyState
            v-else-if="!filtered.length"
            plain
            :title="keyword ? '没有匹配的模板' : `还没有 ${typeLabel(activeType)} 模板`"
            :description="keyword
              ? '换一个关键词，或清空搜索后查看全部模板。'
              : '在规则编辑器里点「存为模板」，或在这里直接新建一个 JSON 模板。'"
          >
            <template #actions>
              <el-button v-if="keyword" size="small" @click="handleKeywordChange('')">清空搜索</el-button>
              <el-button v-else size="small" @click="openCreate">新建模板</el-button>
            </template>
          </EmptyState>
          <template v-else>
            <button
              v-for="row in filtered"
              :key="row.id"
              type="button"
              class="md-item template-item"
              :class="{ 'is-active': String(selectedId) === String(row.id) }"
              :title="`${row.name} · ${preview(row)}`"
              @click="selectTemplate(row)"
            >
              <span class="md-item-main">
                <span class="md-item-title">
                  <span>{{ row.name }}</span>
                </span>
                <span class="md-item-meta">
                  <span class="mono">{{ preview(row) }}</span>
                </span>
              </span>
              <span class="md-item-flags">
                <PtBadge :type="typeTag(row.resourceType)">{{ typeLabel(row.resourceType) }}</PtBadge>
              </span>
            </button>
          </template>
        </div>

        <div class="md-list-foot">
          <div class="md-kbd-hint">
            <kbd>↑</kbd><kbd>↓</kbd> 切换 · <kbd>Esc</kbd> 收起
          </div>
        </div>
      </aside>

      <button type="button" class="md-scrim" aria-label="关闭详情" @click="closeRightPanel" />

      <section v-if="importVisible" class="md-detail-panel is-editor">
        <button type="button" class="md-detail-close" aria-label="关闭导入" @click="closeRightPanel">
          <PtIcon name="x" :size="16" />
        </button>
        <div class="template-editor">
          <header class="template-editor-head">
            <div class="template-title-block">
              <div class="md-tag-row">
                <PtBadge tone="warn">导入</PtBadge>
                <span class="mono">模板包</span>
              </div>
              <h2 class="template-title">导入模板包</h2>
              <p class="template-subtitle">{{ importFile?.name || '未选择文件' }} · 先校验再写入，整包校验失败不会写入任何模板</p>
            </div>
            <div class="template-head-actions">
              <el-button size="small" :disabled="importLoading" @click="pickImportFile">重新选择文件</el-button>
              <el-button size="small" @click="closeRightPanel">收起</el-button>
            </div>
          </header>
          <div class="template-editor-body">
            <el-alert
              v-if="importErrors.length"
              type="error"
              :closable="false"
              title="模板包校验失败，整包未写入"
              class="payload-invalid"
            >
              <div v-for="(item, index) in importErrors" :key="index" class="import-error">
                {{ item.file || item.rule || '-' }}：{{ item.message }}
              </div>
            </el-alert>
            <template v-if="importLoading && !importPreview && !importErrors.length">
              <LoadingSkeleton :rows="3" />
            </template>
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
              <el-alert type="success" :closable="false" title="导入完成" style="margin-bottom: 10px">
                新增 {{ importResult.created }}，覆盖 {{ importResult.updated }}。
              </el-alert>
              <ul class="conflict-list">
                <li v-for="(item, index) in importResult.notes" :key="index">{{ item }}</li>
              </ul>
            </template>
          </div>
          <footer class="template-editor-footer">
            <span class="muted">{{ importLoading ? '正在校验模板包…' : (importResult ? '已写入当前项目模板库' : (importPreview ? '确认后写入当前项目模板库' : '校验未通过')) }}</span>
            <div class="md-detail-footer-actions">
              <el-button @click="closeRightPanel">{{ importResult ? '完成' : '取消' }}</el-button>
              <el-button v-if="importPreview" type="primary" :loading="importLoading" @click="runImport">
                确认导入
              </el-button>
            </div>
          </footer>
        </div>
      </section>

      <section v-else-if="editorVisible" class="md-detail-panel is-editor">
        <button type="button" class="md-detail-close" aria-label="关闭新建" @click="closeRightPanel">
          <PtIcon name="x" :size="16" />
        </button>
        <div class="template-editor">
          <header class="template-editor-head">
            <div class="template-title-block">
              <div class="md-tag-row">
                <PtBadge :type="typeTag(createForm.resourceType)">{{ typeLabel(createForm.resourceType) }}</PtBadge>
                <span class="mono">新建模板</span>
              </div>
              <h2 class="template-title">新建{{ typeLabel(createForm.resourceType) }}模板</h2>
              <p class="template-subtitle">填写常用字段即可创建；保存后自动打开右侧编辑并生成版本历史。</p>
            </div>
            <div class="template-head-actions">
              <el-button size="small" :loading="importLoading" @click="pickImportFile">导入模板包</el-button>
              <el-button size="small" @click="closeRightPanel">收起</el-button>
            </div>
          </header>
          <div class="template-editor-body">
            <section class="md-section">
              <el-form label-position="top" class="structured-form" @submit.prevent>
                <el-row :gutter="12">
                  <el-col :span="9">
                    <el-form-item label="模板类型" required>
                      <el-select
                        :model-value="createForm.resourceType"
                        style="width: 100%"
                        @update:model-value="handleCreateTypeChange"
                      >
                        <el-option label="HTTP 规则" value="HTTP" />
                        <el-option label="方法规则" value="METHOD" />
                      </el-select>
                    </el-form-item>
                  </el-col>
                  <el-col :span="15">
                    <el-form-item label="模板名称" required :error="createErrors.name">
                      <el-input
                        v-model="createForm.name"
                        maxlength="128"
                        show-word-limit
                        placeholder="例如：订单查询 - 固定返回"
                        @input="createErrors.name = ''"
                      />
                    </el-form-item>
                  </el-col>
                </el-row>

                <el-alert
                  v-if="!createPayloadObject"
                  type="error"
                  :closable="false"
                  show-icon
                  title="模板内容不是合法 JSON 对象"
                  class="payload-invalid"
                >
                  <template #default>展开下方「高级 JSON」修正，或点「载入示例」重新开始。</template>
                </el-alert>
                <template v-else-if="createForm.resourceType === 'HTTP'">
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="方法">
                        <el-select
                          :model-value="createPayloadObject.method || 'GET'"
                          style="width: 100%"
                          @update:model-value="(value) => patchCreatePayload({ method: value })"
                        >
                          <el-option v-for="method in HTTP_METHODS" :key="method" :label="method" :value="method" />
                        </el-select>
                      </el-form-item>
                    </el-col>
                    <el-col :span="16">
                      <el-form-item label="路径">
                        <el-input
                          class="mono"
                          placeholder="/orders/{id}"
                          :model-value="createPayloadObject.path || ''"
                          @update:model-value="(value) => patchCreatePayload({ path: value })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="状态码">
                        <el-input-number
                          :model-value="Number(createPayloadObject.statusCode ?? 200)"
                          :min="100"
                          :max="599"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchCreatePayload({ statusCode: Number(value ?? 200) })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="Content-Type">
                        <el-input
                          class="mono"
                          placeholder="application/json"
                          :model-value="createPayloadObject.contentType || ''"
                          @update:model-value="(value) => patchCreatePayload({ contentType: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="6">
                      <el-form-item label="优先级">
                        <el-input-number
                          :model-value="Number(createPayloadObject.priority ?? 0)"
                          :min="0"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchCreatePayload({ priority: Number(value ?? 0) })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="响应体">
                    <el-input
                      type="textarea"
                      :rows="6"
                      spellcheck="false"
                      class="mono"
                      placeholder='{"id": 1}'
                      :model-value="createPayloadObject.responseBody || ''"
                      @update:model-value="(value) => patchCreatePayload({ responseBody: value })"
                    />
                  </el-form-item>
                </template>
                <template v-else>
                  <el-row :gutter="12">
                    <el-col :span="14">
                      <el-form-item label="类名">
                        <el-input
                          class="mono"
                          placeholder="com.example.DemoService"
                          :model-value="createPayloadObject.className || ''"
                          @update:model-value="(value) => patchCreatePayload({ className: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="方法名">
                        <el-input
                          class="mono"
                          placeholder="findOrder"
                          :model-value="createPayloadObject.methodName || ''"
                          @update:model-value="(value) => patchCreatePayload({ methodName: value })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="参数匹配">
                        <el-select
                          :model-value="createPayloadObject.argMatchType || 'NONE'"
                          style="width: 100%"
                          @update:model-value="(value) => patchCreatePayload({ argMatchType: value, argMatchValue: value === 'NONE' ? null : (createPayloadObject.argMatchValue ?? '') })"
                        >
                          <el-option label="不限制参数" value="NONE" />
                          <el-option label="等于" value="EQUALS" />
                          <el-option label="包含" value="CONTAINS" />
                          <el-option label="正则" value="REGEX" />
                        </el-select>
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="匹配值">
                        <el-input
                          class="mono"
                          :disabled="(createPayloadObject.argMatchType || 'NONE') === 'NONE'"
                          placeholder="参数匹配不是 NONE 时必填"
                          :model-value="createPayloadObject.argMatchValue ?? ''"
                          @update:model-value="(value) => patchCreatePayload({ argMatchValue: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="6">
                      <el-form-item label="优先级">
                        <el-input-number
                          :model-value="Number(createPayloadObject.priority ?? 0)"
                          :min="0"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchCreatePayload({ priority: Number(value ?? 0) })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="返回 JSON">
                    <el-input
                      type="textarea"
                      :rows="6"
                      spellcheck="false"
                      class="mono"
                      placeholder='{"ok": true}'
                      :model-value="createPayloadObject.returnJson || ''"
                      @update:model-value="(value) => patchCreatePayload({ returnJson: value })"
                    />
                  </el-form-item>
                </template>
              </el-form>

              <el-collapse v-model="createAdvancedOpen" class="advanced-json">
                <el-collapse-item name="json" title="高级 JSON 编辑（低频：匹配头、查询、响应头、Sequence 等）">
                  <div class="payload-toolbar">
                    <span class="muted">保存路径 / 方法 / 匹配条件 / 返回值等字段；不要包含环境和有效期。</span>
                    <div class="payload-toolbar-actions">
                      <el-button size="small" link @mousedown.prevent @click="createPayloadJson.format">格式化</el-button>
                      <el-button size="small" link @click="loadExample">载入示例</el-button>
                    </div>
                  </div>
                  <el-form label-position="top" @submit.prevent>
                    <el-form-item label="模板内容（JSON）" required :error="createErrors.payload">
                      <el-input
                        v-model="createForm.payload"
                        type="textarea"
                        :rows="12"
                        spellcheck="false"
                        class="mono"
                        @input="createErrors.payload = ''"
                        @blur="createPayloadJson.onBlur"
                        @paste="createPayloadJson.onPaste"
                      />
                    </el-form-item>
                  </el-form>
                </el-collapse-item>
              </el-collapse>
            </section>
          </div>
          <footer class="template-editor-footer">
            <span class="muted">{{ createDirty ? '有未保存的修改' : '示例内容已预填，可直接修改' }}</span>
            <div class="md-detail-footer-actions">
              <el-button @click="cancelCreate">取消</el-button>
              <el-button type="primary" :loading="saving" @click="saveTemplate">创建模板</el-button>
            </div>
          </footer>
        </div>
      </section>

      <section v-else-if="editing" class="md-detail-panel is-editor">
        <button type="button" class="md-detail-close" aria-label="关闭详情" @click="closeRightPanel">
          <PtIcon name="x" :size="16" />
        </button>

        <div class="template-editor">
          <header class="template-editor-head">
            <div class="template-title-block">
              <div class="md-tag-row">
                <PtBadge :type="typeTag(editing.resourceType)">{{ typeLabel(editing.resourceType) }}</PtBadge>
                <span class="mono">模板 #{{ editing.id }}</span>
              </div>
              <EditableTitle
                v-model="editForm.name"
                fallback="未命名模板"
                :invalid="Boolean(editErrors.name)"
                input-width="520px"
                class="template-title"
                @change="editErrors.name = ''"
              />
              <p class="template-subtitle">{{ preview(editing) }} · 创建于 {{ formatTime(editing.createdAt) }}</p>
              <p v-if="editErrors.name" class="field-error">{{ editErrors.name }}</p>
            </div>
            <div class="template-head-actions">
              <el-button size="small" @click="copyPayload">复制 JSON</el-button>
              <el-button size="small" @click="applyTemplate(editing)">应用到新规则</el-button>
              <el-button size="small" type="danger" plain @click="removeTemplate(editing)">删除</el-button>
              <el-button size="small" @click="closeRightPanel">收起</el-button>
            </div>
          </header>

          <div class="template-editor-body">
            <section class="md-section">
              <div class="md-section-title">
                <span>常用字段</span>
                <small>直接填写；匹配头 / 查询 / 响应头等低频字段收在高级 JSON 中</small>
              </div>
              <el-alert
                v-if="!editPayloadObject"
                type="error"
                :closable="false"
                show-icon
                title="模板内容不是合法 JSON 对象"
                class="payload-invalid"
              >
                <template #default>
                  展开下方「高级 JSON」修正内容，或点「载入示例」重新开始。
                </template>
              </el-alert>
              <el-form v-else label-position="top" class="structured-form" @submit.prevent>
                <template v-if="editing.resourceType === 'HTTP'">
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="方法">
                        <el-select
                          :model-value="editPayloadObject.method || 'GET'"
                          style="width: 100%"
                          @update:model-value="(value) => patchEditPayload({ method: value })"
                        >
                          <el-option v-for="method in HTTP_METHODS" :key="method" :label="method" :value="method" />
                        </el-select>
                      </el-form-item>
                    </el-col>
                    <el-col :span="16">
                      <el-form-item label="路径">
                        <el-input
                          class="mono"
                          placeholder="/orders/{id}"
                          :model-value="editPayloadObject.path || ''"
                          @update:model-value="(value) => patchEditPayload({ path: value })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="状态码">
                        <el-input-number
                          :model-value="Number(editPayloadObject.statusCode ?? 200)"
                          :min="100"
                          :max="599"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchEditPayload({ statusCode: Number(value ?? 200) })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="Content-Type">
                        <el-input
                          class="mono"
                          placeholder="application/json"
                          :model-value="editPayloadObject.contentType || ''"
                          @update:model-value="(value) => patchEditPayload({ contentType: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="6">
                      <el-form-item label="优先级">
                        <el-input-number
                          :model-value="Number(editPayloadObject.priority ?? 0)"
                          :min="0"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchEditPayload({ priority: Number(value ?? 0) })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="响应体">
                    <el-input
                      type="textarea"
                      :rows="6"
                      spellcheck="false"
                      class="mono"
                      placeholder='{"id": 1}'
                      :model-value="editPayloadObject.responseBody || ''"
                      @update:model-value="(value) => patchEditPayload({ responseBody: value })"
                    />
                  </el-form-item>
                </template>
                <template v-else>
                  <el-row :gutter="12">
                    <el-col :span="14">
                      <el-form-item label="类名">
                        <el-input
                          class="mono"
                          placeholder="com.example.DemoService"
                          :model-value="editPayloadObject.className || ''"
                          @update:model-value="(value) => patchEditPayload({ className: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="方法名">
                        <el-input
                          class="mono"
                          placeholder="findOrder"
                          :model-value="editPayloadObject.methodName || ''"
                          @update:model-value="(value) => patchEditPayload({ methodName: value })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-row :gutter="12">
                    <el-col :span="8">
                      <el-form-item label="参数匹配">
                        <el-select
                          :model-value="editPayloadObject.argMatchType || 'NONE'"
                          style="width: 100%"
                          @update:model-value="(value) => patchEditPayload({ argMatchType: value, argMatchValue: value === 'NONE' ? null : (editPayloadObject.argMatchValue ?? '') })"
                        >
                          <el-option label="不限制参数" value="NONE" />
                          <el-option label="等于" value="EQUALS" />
                          <el-option label="包含" value="CONTAINS" />
                          <el-option label="正则" value="REGEX" />
                        </el-select>
                      </el-form-item>
                    </el-col>
                    <el-col :span="10">
                      <el-form-item label="匹配值">
                        <el-input
                          class="mono"
                          :disabled="(editPayloadObject.argMatchType || 'NONE') === 'NONE'"
                          placeholder="参数匹配不是 NONE 时必填"
                          :model-value="editPayloadObject.argMatchValue ?? ''"
                          @update:model-value="(value) => patchEditPayload({ argMatchValue: value })"
                        />
                      </el-form-item>
                    </el-col>
                    <el-col :span="6">
                      <el-form-item label="优先级">
                        <el-input-number
                          :model-value="Number(editPayloadObject.priority ?? 0)"
                          :min="0"
                          controls-position="right"
                          style="width: 100%"
                          @update:model-value="(value) => patchEditPayload({ priority: Number(value ?? 0) })"
                        />
                      </el-form-item>
                    </el-col>
                  </el-row>
                  <el-form-item label="返回 JSON">
                    <el-input
                      type="textarea"
                      :rows="6"
                      spellcheck="false"
                      class="mono"
                      placeholder='{"ok": true}'
                      :model-value="editPayloadObject.returnJson || ''"
                      @update:model-value="(value) => patchEditPayload({ returnJson: value })"
                    />
                  </el-form-item>
                </template>
              </el-form>

              <el-collapse v-model="editAdvancedOpen" class="advanced-json">
                <el-collapse-item name="json" title="高级 JSON 编辑（低频：匹配头、查询、响应头、Sequence 等）">
                  <div class="payload-toolbar">
                    <span class="muted">直接编辑完整模板对象；不要包含环境和有效期。</span>
                    <div class="payload-toolbar-actions">
                      <el-button size="small" link @mousedown.prevent @click="editPayloadJson.format">格式化</el-button>
                      <el-button size="small" link @click="loadEditExample">载入示例</el-button>
                    </div>
                  </div>
                  <el-form label-position="top" @submit.prevent>
                    <el-form-item label="模板内容（JSON）" required :error="editErrors.payload">
                      <el-input
                        v-model="editForm.payload"
                        type="textarea"
                        :rows="12"
                        spellcheck="false"
                        class="mono"
                        @input="editErrors.payload = ''"
                        @blur="editPayloadJson.onBlur"
                        @paste="editPayloadJson.onPaste"
                      />
                    </el-form-item>
                  </el-form>
                </el-collapse-item>
              </el-collapse>
            </section>

            <section class="md-section version-section">
              <div class="md-section-title">
                <span>版本历史</span>
                <small v-if="versions.length">最近 {{ versions.length }} 个版本</small>
              </div>
              <LoadingSkeleton v-if="versionLoading" :rows="3" />
              <EmptyState
                v-else-if="!versions.length"
                plain
                title="还没有历史版本"
                description="首次保存修改后会生成 v1，之后每次保存都会保留旧内容。"
              />
              <template v-else>
                <div class="version-list">
                  <button
                    v-for="version in versions"
                    :key="version.id"
                    type="button"
                    class="version-row"
                    :class="{ 'is-active': versionPreview?.id === version.id }"
                    @click="versionPreview = version"
                  >
                    <span class="version-no">v{{ version.versionNumber }}</span>
                    <span class="version-summary">{{ version.summary || '-' }}</span>
                    <span class="version-time">{{ formatTime(version.createdAt) }}</span>
                  </button>
                </div>
                <div v-if="versionPreview" class="version-preview">
                  <div class="muted" style="margin: 10px 0 6px">
                    v{{ versionPreview.versionNumber }} · {{ versionPreview.summary }}
                  </div>
                  <pre class="json-box small-box">{{ pretty(versionPreview.payload) }}</pre>
                </div>
              </template>
            </section>
          </div>

          <footer class="template-editor-footer">
            <span class="muted">{{ dirty ? '有未保存的修改' : '所有修改已保存' }}</span>
            <div class="md-detail-footer-actions">
              <el-button :disabled="!dirty" @click="openEditor(editing)">重置</el-button>
              <el-button type="primary" :loading="saving" @click="saveEdit">保存修改</el-button>
            </div>
          </footer>
        </div>
      </section>

      <section v-else class="md-detail-panel">
        <div class="md-empty">
          <div class="md-empty-icon"><PtIcon name="file" :size="20" /></div>
          <h3>选择一个模板</h3>
          <p>从左侧选中模板即可在右侧用常用字段编辑内容、回看历史版本，也可以把它应用到一条新规则。</p>
          <div class="md-empty-actions">
            <el-button @click="openCreate">新建模板</el-button>
          </div>
          <div class="md-kbd-hint"><kbd>↑</kbd><kbd>↓</kbd> 切换模板 · <kbd>Esc</kbd> 取消选中</div>
        </div>
      </section>
    </div>

  </div>
</template>

<style scoped>
.templates-layout {
  grid-template-columns: clamp(380px, 30vw, 480px) minmax(0, 1fr);
}

.template-item {
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 8px;
  overflow: hidden;
}

.template-item .md-item-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.template-item .md-item-title {
  flex: 0 1 auto;
  max-width: 52%;
  display: block;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.template-item .md-item-meta {
  flex: 1 1 60px;
  min-width: 0;
  margin-top: 0;
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 11px;
}

.type-switch {
  display: flex;
  width: 100%;
  margin-bottom: var(--pt-space-2);
}

.type-switch :deep(.el-radio-button) {
  flex: 1;
}

.type-switch :deep(.el-radio-button__inner) {
  width: 100%;
}

.type-count {
  margin-left: 4px;
  opacity: .72;
  font-variant-numeric: tabular-nums;
}

.md-item-meta {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.template-editor {
  height: 100%;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

.template-editor-head {
  flex: none;
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: var(--pt-space-4);
  padding: var(--pt-space-4) var(--pt-space-5);
  border-bottom: 1px solid var(--pt-line-soft);
}

.template-title-block {
  min-width: 0;
}

.template-title {
  margin-top: 7px;
  font-size: var(--pt-font-lg);
  font-weight: 650;
}

.template-subtitle {
  margin: 4px 0 0;
  font-size: var(--pt-font-xs);
  line-height: 1.6;
  color: var(--pt-muted);
}

.template-head-actions {
  flex: none;
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex-wrap: wrap;
  justify-content: flex-end;
}

.template-editor-body {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: var(--pt-space-4) var(--pt-space-5);
}

.template-editor-footer {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  padding: 11px var(--pt-space-5);
  border-top: 1px solid var(--pt-line-soft);
  background: var(--pt-panel);
}

.field-error {
  margin: 4px 0 0;
  font-size: var(--pt-font-xs);
  color: var(--pt-danger);
}

.payload-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-2);
  width: 100%;
  margin-bottom: var(--pt-space-2);
}

.payload-toolbar-actions {
  display: flex;
  align-items: center;
  gap: var(--pt-space-2);
  flex: none;
}

.version-list {
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  overflow: hidden;
}

.version-row {
  display: grid;
  grid-template-columns: 54px minmax(0, 1fr) 156px;
  align-items: center;
  gap: var(--pt-space-2);
  width: 100%;
  padding: 8px 10px;
  border: none;
  border-bottom: 1px solid var(--pt-line-soft);
  background: transparent;
  color: var(--pt-text);
  text-align: left;
  cursor: pointer;
}

.version-row:last-child {
  border-bottom: none;
}

.version-row:hover {
  background: var(--pt-row-hover);
}

.version-row.is-active {
  background: var(--pt-accent-soft);
}

.version-no {
  font-family: var(--pt-mono);
  font-size: 11.5px;
  color: var(--pt-accent-text);
}

.version-summary {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: var(--pt-font-sm);
}

.version-time {
  font-size: 11px;
  color: var(--pt-faint);
  white-space: nowrap;
}

.version-preview :deep(.json-box) {
  max-height: 260px;
  overflow: auto;
}

.structured-form :deep(.el-form-item) {
  margin-bottom: 12px;
}

.structured-form :deep(.el-form-item__label) {
  margin-bottom: 3px;
  font-size: 11.5px;
  line-height: 1.4;
  color: var(--pt-muted);
}

.advanced-json {
  margin-top: 4px;
  border-top: 1px solid var(--pt-line-soft);
  border-bottom: none;
}

.advanced-json :deep(.el-collapse-item__header) {
  height: 36px;
  font-size: 11.5px;
  color: var(--pt-muted);
  background: transparent;
}

.advanced-json :deep(.el-collapse-item__wrap) {
  border-bottom: none;
  background: transparent;
}

.advanced-json :deep(.el-collapse-item__content) {
  padding-bottom: 4px;
}

.payload-invalid {
  margin-bottom: 10px;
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

@media (max-width: 1100px) {
  .template-editor-head {
    flex-direction: column;
  }

  .template-head-actions {
    justify-content: flex-start;
  }

  .template-editor {
    height: 100dvh;
  }

  .template-editor-body {
    padding-bottom: 24px;
  }
}

@media (max-width: 760px) {
  .template-editor-head,
  .template-editor-body,
  .template-editor-footer {
    padding-left: var(--pt-space-4);
    padding-right: var(--pt-space-4);
  }

  .version-row {
    grid-template-columns: 48px minmax(0, 1fr);
  }

  .version-time {
    display: none;
  }
}
</style>
