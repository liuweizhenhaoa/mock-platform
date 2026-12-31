<script setup>
import { computed, ref, watch } from 'vue'
import { getContractDriftStatus } from '../api/httpRules'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  visible: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environmentCode: { type: String, default: '' }
})
const emit = defineEmits(['update:visible', 'open-rule'])

const loading = ref(false)
const error = ref('')
const payload = ref(null)

const hasSnapshot = computed(() => Boolean(payload.value?.hasSnapshot))
const summary = computed(() => payload.value?.summary || {})
const snapshot = computed(() => payload.value?.snapshot || {})
const missingRows = computed(() => (Array.isArray(payload.value?.missing) ? payload.value.missing : []))
const driftRows = computed(() => (Array.isArray(payload.value?.drift) ? payload.value.drift : []))
const extraRows = computed(() => (Array.isArray(payload.value?.extra) ? payload.value.extra : []))

const badge = computed(() => {
  if (!payload.value) return { tone: 'neutral', label: '待检查' }
  if (!hasSnapshot.value) return { tone: 'neutral', label: '暂无契约快照' }
  if (summary.value.clean) return { tone: 'ok', label: '契约一致' }
  return { tone: 'warn', label: `发现漂移：缺失 ${summary.value.missing || 0} · 不一致 ${summary.value.drift || 0} · 文档外 ${summary.value.extra || 0}` }
})

function summaryText() {
  const s = summary.value
  const parts = [
    `契约操作 ${s.contractOperations ?? 0} 个`,
    `一致 ${s.ok ?? 0}`,
    `缺失 ${s.missing ?? 0}`,
    `不一致 ${s.drift ?? 0}`,
    `文档外 ${s.extra ?? 0}`
  ]
  if (s.unsupported) parts.push(`不支持 ${s.unsupported}`)
  return parts.join(' · ')
}

watch(
  () => props.visible,
  (open) => {
    if (!open) return
    error.value = ''
    payload.value = null
    load()
  }
)

async function load() {
  if (!props.projectId || !props.environmentCode) {
    error.value = '请先选择项目与环境'
    payload.value = null
    return
  }
  error.value = ''
  loading.value = true
  try {
    const { data } = await getContractDriftStatus(props.projectId, props.environmentCode)
    payload.value = data
  } catch (err) {
    payload.value = null
    error.value = err?.response?.data?.message || err?.message || '契约漂移检查加载失败'
  } finally {
    loading.value = false
  }
}

function close() {
  emit('update:visible', false)
}

function openRule(ruleId) {
  if (ruleId) emit('open-rule', ruleId)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="契约漂移检查"
    width="min(860px, 95vw)"
    top="6vh"
    :close-on-click-modal="false"
    @update:model-value="(value) => emit('update:visible', value)"
  >
    <div v-loading="loading">
      <p class="drift-tip">
        用最近一次契约同步保存的 OpenAPI/Swagger 快照，与当前环境的规则比对：契约有但规则缺失、
        契约响应与规则内容不一致、契约之外的启用规则。只读，不改规则。
      </p>

      <div class="drift-toolbar">
        <PtBadge :tone="badge.tone" data-testid="drift-state">{{ badge.label }}</PtBadge>
        <span v-if="hasSnapshot" class="drift-summary" data-testid="drift-summary">{{ summaryText() }}</span>
        <el-button size="small" plain data-testid="drift-refresh" @click="load">重新检查</el-button>
      </div>

      <p v-if="error" class="drift-error" data-testid="drift-error">{{ error }}</p>

      <div v-if="payload && !hasSnapshot" class="drift-empty" data-testid="drift-empty">
        {{ payload.message }}
      </div>

      <template v-if="hasSnapshot">
        <div class="drift-snapshot" data-testid="drift-snapshot">
          <span>快照：{{ snapshot.sourceName || '未命名文档' }}</span>
          <span>{{ snapshot.operationCount }} 个操作</span>
          <span>同步于 {{ snapshot.uploadedAt || '' }}（{{ snapshot.uploadedBy || '未知' }}）</span>
        </div>

        <div
          v-if="missingRows.length"
          class="drift-section"
          data-testid="drift-missing"
        >
          <div class="drift-section-title">契约有、规则缺失（{{ missingRows.length }}）</div>
          <div
            v-for="row in missingRows"
            :key="row.key"
            class="drift-row"
            data-testid="drift-missing-row"
          >
            <b class="mono">{{ row.method }} {{ row.path }}</b>
            <span class="drift-muted">{{ row.reason || '当前环境没有任何规则能覆盖这个操作' }}</span>
          </div>
        </div>

        <div v-if="driftRows.length" class="drift-section" data-testid="drift-drift">
          <div class="drift-section-title">契约响应与规则内容不一致（{{ driftRows.length }}）</div>
          <div
            v-for="row in driftRows"
            :key="row.key"
            class="drift-row"
            data-testid="drift-drift-row"
          >
            <b class="mono">{{ row.method }} {{ row.path }}</b>
            <span class="drift-muted">{{ row.reason || '响应内容与契约示例不同' }}</span>
            <el-button
              v-if="row.ruleId"
              size="small"
              text
              type="primary"
              data-testid="drift-open-rule"
              @click="openRule(row.ruleId)"
            >打开规则</el-button>
          </div>
        </div>

        <div v-if="extraRows.length" class="drift-section" data-testid="drift-extra">
          <div class="drift-section-title">契约之外的启用规则（{{ extraRows.length }}）</div>
          <div
            v-for="row in extraRows"
            :key="row.ruleId"
            class="drift-row"
            data-testid="drift-extra-row"
          >
            <b class="mono">{{ row.method }} {{ row.path }}</b>
            <span class="drift-muted">{{ row.ruleName }}</span>
            <el-button
              size="small"
              text
              type="primary"
              data-testid="drift-open-extra"
              @click="openRule(row.ruleId)"
            >打开规则</el-button>
          </div>
        </div>

        <div
          v-if="summary.clean"
          class="drift-clean"
          data-testid="drift-clean"
        >
          契约里的每个操作都有规则覆盖、响应内容一致，也没有文档外的启用规则。
        </div>
      </template>
    </div>
    <template #footer>
      <el-button @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.drift-tip {
  margin: 0 0 12px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
  line-height: 1.6;
}

.drift-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.drift-summary {
  flex: 1 1 240px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.drift-error {
  margin: 0 0 12px;
  color: var(--el-color-danger);
  font-size: 13px;
}

.drift-empty {
  padding: 14px 12px;
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
  border: 1px dashed var(--el-border-color);
  color: var(--el-text-color-regular);
  font-size: 13px;
  line-height: 1.6;
}

.drift-snapshot {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  margin-bottom: 12px;
}

.drift-section {
  margin-bottom: 14px;
}

.drift-section-title {
  font-weight: 600;
  font-size: 13px;
  margin-bottom: 6px;
}

.drift-row {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
  padding: 6px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  margin-bottom: 6px;
  font-size: 13px;
}

.drift-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  flex: 1 1 240px;
  word-break: break-word;
}

.drift-clean {
  padding: 14px 12px;
  border-radius: 6px;
  background: var(--el-color-success-light-9);
  border: 1px solid var(--el-color-success-light-5);
  color: var(--el-text-color-regular);
  font-size: 13px;
}
</style>
