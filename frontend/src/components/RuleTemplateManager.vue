<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from '../element'
import {
  dryRunRuleTemplateImport,
  executeRuleTemplateImport,
  exportRuleTemplates,
  listRuleTemplateVersions,
  updateRuleTemplate
} from '../api/templates'
import { formatDateTime } from '../utils/time'
import { useJsonFormat } from '../composables/useJsonFormat'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, required: true },
  resourceType: { type: String, required: true },
  title: { type: String, default: '规则模板' },
  templates: { type: Array, default: () => [] },
  hint: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'apply', 'delete', 'changed'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const editVisible = ref(false)
const editTarget = ref(null)
const editName = ref('')
const editPayload = ref('')
const editSaving = ref(false)

const jsonFormat = useJsonFormat()
const editPayloadJson = jsonFormat.bind(
  () => editPayload.value,
  (text) => { editPayload.value = text },
  '模板内容'
)

const versionVisible = ref(false)
const versionTarget = ref(null)
const versions = ref([])
const versionLoading = ref(false)
const versionPreview = ref(null)

const importInput = ref(null)
const importLoading = ref(false)
const importFile = ref(null)
const importPreview = ref(null)
const importErrors = ref([])
const importMode = ref('merge')
const importResult = ref(null)
const importVisible = ref(false)

watch(
  () => props.resourceType,
  () => {
    importVisible.value = false
    importPreview.value = null
    importResult.value = null
  }
)

function formatTime(value) {
  return value ? formatDateTime(value) : '-'
}

function prettyPayload(payload) {
  try {
    return JSON.stringify(JSON.parse(payload), null, 2)
  } catch (error) {
    return payload || ''
  }
}

function openEdit(template) {
  editTarget.value = template
  editName.value = template.name
  editPayload.value = prettyPayload(template.payload)
  editVisible.value = true
}

async function saveEdit() {
  if (!editTarget.value) return
  if (!editName.value.trim()) {
    ElMessage.warning('请填写模板名称')
    return
  }
  let payload
  try {
    payload = JSON.stringify(JSON.parse(editPayload.value))
  } catch (error) {
    ElMessage.error('模板内容不是合法 JSON')
    return
  }
  editSaving.value = true
  try {
    await updateRuleTemplate(props.projectId, editTarget.value.id, {
      name: editName.value.trim(),
      resourceType: props.resourceType,
      payload
    })
    ElMessage.success('模板已更新，并保留历史版本')
    editVisible.value = false
    emit('changed')
  } catch (error) {
    // The shared axios interceptor already shows the server message.
  } finally {
    editSaving.value = false
  }
}

async function openVersions(template) {
  versionTarget.value = template
  versions.value = []
  versionPreview.value = null
  versionVisible.value = true
  versionLoading.value = true
  try {
    const { data } = await listRuleTemplateVersions(props.projectId, template.id)
    versions.value = data || []
  } catch (error) {
    versions.value = []
  } finally {
    versionLoading.value = false
  }
}

async function exportTemplates() {
  try {
    const { data } = await exportRuleTemplates(props.projectId)
    const blob = data instanceof Blob ? data : new Blob([data], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = `mock-templates-${props.resourceType.toLowerCase()}.json`
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    URL.revokeObjectURL(url)
    ElMessage.success(`已导出 ${props.templates.length} 个模板`)
  } catch (error) {
    // The shared axios interceptor already shows the server message.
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
  importLoading.value = true
  try {
    const { data } = await dryRunRuleTemplateImport(props.projectId, file)
    importPreview.value = data
    importMode.value = data.update > 0 ? 'merge' : 'copy'
    importVisible.value = true
  } catch (error) {
    importErrors.value = error.response?.data?.errors || []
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
      props.projectId, importFile.value, importMode.value)
    importResult.value = data
    importPreview.value = null
    emit('changed')
  } catch (error) {
    importErrors.value = error.response?.data?.errors || []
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
  emit('changed')
}
</script>

<template>
  <el-dialog v-model="visible" :title="title" width="720px">
    <el-alert
      type="info"
      :closable="false"
      :title="hint || '模板保存规则字段；应用后仍需选择环境并保存。每次修改都会保留历史版本。'"
      style="margin-bottom: 12px"
    />
    <div class="manager-toolbar">
      <el-button size="small" @click="pickImportFile" :loading="importLoading">导入模板包</el-button>
      <el-button size="small" @click="exportTemplates">导出模板包</el-button>
      <input
        ref="importInput"
        type="file"
        accept=".json,application/json"
        style="display: none"
        @change="onImportFile"
      />
      <span class="muted">共 {{ templates.length }} 个</span>
    </div>
    <el-table :data="templates" border size="small" max-height="380">
      <el-table-column prop="name" label="模板名称" min-width="200" show-overflow-tooltip />
      <el-table-column label="创建时间" width="170">
        <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="220" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" size="small" @click="emit('apply', row)">应用</el-button>
          <el-button link type="primary" size="small" @click="openEdit(row)">编辑</el-button>
          <el-button link type="primary" size="small" @click="openVersions(row)">版本</el-button>
          <el-button link type="danger" size="small" @click="emit('delete', row)">删除</el-button>
        </template>
      </el-table-column>
    </el-table>
    <el-empty v-if="!templates.length" description="还没有模板，可在新建规则时点“存为模板”" :image-size="60" />

    <el-dialog v-model="editVisible" title="编辑模板" width="640px" append-to-body>
      <el-form label-position="top">
        <el-form-item label="模板名称" required>
          <el-input v-model="editName" maxlength="128" show-word-limit />
        </el-form-item>
        <el-form-item label="模板内容（JSON）" required>
          <div class="json-format-tools">
            <el-button
              size="small"
              link
              type="primary"
              title="格式化为 2 空格缩进；失焦或粘贴时也会自动格式化"
              @mousedown.prevent
              @click="editPayloadJson.format"
            >格式化</el-button>
          </div>
          <el-input
            v-model="editPayload"
            type="textarea"
            :rows="14"
            spellcheck="false"
            class="mono"
            @blur="editPayloadJson.onBlur"
            @paste="editPayloadJson.onPaste"
          />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        title="保存后生成新版本；旧版本可在“版本”中回看。"
        style="margin-bottom: 8px"
      />
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="editSaving" @click="saveEdit">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="versionVisible"
      :title="`版本历史 · ${versionTarget?.name || '模板'}`"
      width="720px"
      append-to-body
    >
      <el-table :data="versions" v-loading="versionLoading" border size="small" max-height="360">
        <el-table-column label="版本" width="70">
          <template #default="{ row }">v{{ row.versionNumber }}</template>
        </el-table-column>
        <el-table-column prop="summary" label="变更摘要" min-width="160" show-overflow-tooltip />
        <el-table-column prop="actor" label="操作人" width="100" show-overflow-tooltip />
        <el-table-column label="时间" width="165">
          <template #default="{ row }">{{ formatTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="80">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="versionPreview = row">查看</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div v-if="versionPreview" class="version-preview">
        <div class="muted" style="margin: 10px 0 6px">
          v{{ versionPreview.versionNumber }} · {{ versionPreview.summary }}
        </div>
        <pre class="json-box small-box">{{ prettyPayload(versionPreview.payload) }}</pre>
      </div>
      <el-empty v-if="!versionLoading && !versions.length" description="暂无版本记录" :image-size="60" />
    </el-dialog>

    <el-dialog v-model="importVisible" title="导入模板包" width="640px" append-to-body @closed="closeImport">
      <el-alert
        v-if="importErrors.length"
        type="error"
        :closable="false"
        title="模板包校验失败，整包未写入"
        style="margin-bottom: 12px"
      >
        <div v-for="(item, index) in importErrors" :key="index" class="import-error">
          {{ item.path || '-' }}：{{ item.message }}
        </div>
      </el-alert>
      <template v-if="importPreview">
        <el-descriptions :column="3" border size="small" style="margin-bottom: 12px">
          <el-descriptions-item label="模板总数">{{ importPreview.total }}</el-descriptions-item>
          <el-descriptions-item label="新增">{{ importPreview.create }}</el-descriptions-item>
          <el-descriptions-item label="同名校验">{{ importPreview.update }}</el-descriptions-item>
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
        <el-button
          v-if="importPreview"
          type="primary"
          :loading="importLoading"
          @click="runImport"
        >
          确认导入
        </el-button>
      </template>
    </el-dialog>
  </el-dialog>
</template>

<style scoped>
.manager-toolbar {
  display: flex;
  align-items: center;
  gap: 8px;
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
.version-preview :deep(.json-box) {
  max-height: 300px;
  overflow: auto;
}
</style>
