<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from '../element'
import { commitBatchUndo, previewBatchUndo } from '../api/httpRules'
import PtIcon from './ui/PtIcon.vue'

/**
 * 批量回滚预览 + 确认（backlog #5 收尾）：展示这一批「批量加条件 / 批量改响应」每条规则的
 * 改前/现在摘要，确认后仅还原批量范围内的字段，范围外的后续编辑保持不变。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  batchId: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue', 'rolled-back'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const loading = ref(false)
const loadError = ref('')
const preview = ref(null)
const submitting = ref(false)
const submitError = ref('')

const scopeLabel = computed(() => (preview.value?.scope === 'CONDITIONS' ? '批量加条件' : '批量改响应'))
const restorable = computed(() => preview.value?.restorable ?? 0)
const statusLabels = {
  RESTORABLE: '可回滚',
  ALREADY_RESTORED: '已是改前值',
  RULE_MISSING: '已删除'
}
const statusTagType = {
  RESTORABLE: 'warning',
  ALREADY_RESTORED: 'info',
  RULE_MISSING: 'danger'
}

watch(
  () => props.modelValue,
  (open) => {
    if (open) load()
  }
)

async function load() {
  loading.value = true
  loadError.value = ''
  preview.value = null
  submitError.value = ''
  try {
    const { data } = await previewBatchUndo(props.projectId, props.batchId)
    preview.value = data || null
  } catch (error) {
    loadError.value = error?.response?.data?.message || error?.message || '回滚预览加载失败'
  } finally {
    loading.value = false
  }
}

async function confirmUndo() {
  if (submitting.value || !props.batchId) return
  submitting.value = true
  submitError.value = ''
  try {
    const { data } = await commitBatchUndo(props.projectId, props.batchId)
    ElMessage.success(`已回滚 ${data?.affected ?? 0} 条规则的批量改动`)
    emit('rolled-back', data)
    visible.value = false
  } catch (error) {
    submitError.value = error?.response?.data?.message || error?.message || '批量回滚失败'
  } finally {
    submitting.value = false
  }
}

function close() {
  if (submitting.value) return
  visible.value = false
}
</script>

<template>
  <el-dialog
    v-model="visible"
    data-testid="batch-undo-dialog"
    title="回滚这批批量修改"
    width="720px"
    append-to-body
    :close-on-click-modal="false"
    :close-on-press-escape="!submitting"
    :show-close="!submitting"
  >
    <div class="undo-body" v-loading="loading">
      <p class="lead">
        这一批「{{ scopeLabel }}」共涉及 {{ (preview?.rows || []).length }} 条规则。
        回滚只还原这批改过的字段，之后对其它字段的编辑保持不变。
      </p>

      <el-alert
        v-if="loadError"
        type="error"
        show-icon
        :closable="false"
        title="无法加载回滚预览"
        :description="loadError"
      />

      <template v-else-if="preview">
        <div class="undo-stats">
          <span class="stat"><PtIcon name="refresh" :size="13" /> 待回滚 {{ preview.restorable }}</span>
          <span class="stat muted">已是改前值 {{ preview.alreadyRestored }}</span>
          <span class="stat muted">已删除跳过 {{ preview.missing }}</span>
        </div>

        <el-table :data="preview.rows" size="small" max-height="320" class="undo-table">
          <el-table-column prop="name" label="规则" min-width="140" show-overflow-tooltip />
          <el-table-column label="状态" width="96">
            <template #default="{ row }">
              <el-tag size="small" :type="statusTagType[row.status] || 'info'">
                {{ statusLabels[row.status] || row.status }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="beforeSummary" label="批量前" min-width="180" show-overflow-tooltip />
          <el-table-column prop="currentSummary" label="现在" min-width="180" show-overflow-tooltip />
          <el-table-column label="范围外的后续编辑" min-width="120">
            <template #default="{ row }">
              <span v-if="!row.otherChangedFields?.length" class="muted">—</span>
              <el-tooltip v-else :content="`回滚不会动这些字段：${row.otherChangedFields.join('、')}`">
                <span class="drift">{{ row.otherChangedFields.join('、') }}</span>
              </el-tooltip>
            </template>
          </el-table-column>
        </el-table>

        <el-alert
          v-if="submitError"
          type="error"
          show-icon
          :closable="false"
          title="回滚失败，未修改任何规则"
          :description="submitError"
        />
      </template>
    </div>

    <template #footer>
      <div class="dialog-footer">
        <span class="footer-hint">
          批次仅保留最近 20 批，服务重启后不可回滚；执行后该批次即消耗，不能重复回滚。
        </span>
        <div class="footer-actions">
          <el-button :disabled="submitting" @click="close">取消</el-button>
          <el-button
            type="danger"
            data-testid="batch-undo-commit"
            :loading="submitting"
            :disabled="loading || Boolean(loadError) || restorable === 0"
            @click="confirmUndo"
          >
            {{ submitting ? '回滚中…' : `确认回滚 ${restorable} 条` }}
          </el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.undo-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-height: 160px;
}

.lead {
  margin: 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--pt-muted);
}

.undo-stats {
  display: flex;
  align-items: center;
  gap: 14px;
  font-size: 12px;
}

.undo-stats .stat {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-weight: 600;
  color: var(--pt-text);
}

.undo-stats .muted,
.undo-table .muted {
  color: var(--pt-muted);
  font-weight: 400;
}

.drift {
  color: var(--pt-warn-text, var(--pt-warning));
  font-size: 12px;
  cursor: help;
}

.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.footer-hint {
  font-size: 12px;
  color: var(--pt-muted);
  text-align: left;
}

.footer-actions {
  display: flex;
  gap: 8px;
  margin-left: auto;
}
</style>
