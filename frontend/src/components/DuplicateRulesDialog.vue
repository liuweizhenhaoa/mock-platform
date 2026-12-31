<script setup>
import { computed, ref, watch } from 'vue'
import { getDuplicateRules } from '../api/httpRules'
import {
  duplicateBadge,
  duplicateFindingHeadline,
  duplicateGroupCount,
  duplicateGroupTitle,
  duplicateLevelLabel,
  duplicateRuleLabel,
  duplicateSummaryText,
  duplicateTypeMeta
} from '../utils/duplicateRules'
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

const groups = computed(() => (Array.isArray(payload.value?.groups) ? payload.value.groups : []))
const summaryText = computed(() => duplicateSummaryText(payload.value?.summary))
const badge = computed(() => duplicateBadge(payload.value?.summary))
const clean = computed(() => Boolean(payload.value?.summary?.clean))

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
    const { data } = await getDuplicateRules(props.projectId, props.environmentCode)
    payload.value = data
  } catch (err) {
    payload.value = null
    error.value = err?.response?.data?.message || err?.message || '重复规则检测加载失败'
  } finally {
    loading.value = false
  }
}

function close() {
  emit('update:visible', false)
}

function openRule(rule) {
  if (rule?.ruleId) emit('open-rule', rule.ruleId)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="重复规则检测"
    width="min(880px, 95vw)"
    top="6vh"
    class="duplicate-dialog"
    :close-on-click-modal="false"
    @update:model-value="(value) => emit('update:visible', value)"
  >
    <div class="duplicate-body" v-loading="loading">
      <p class="duplicate-tip">
        只检查当前环境「已启用且未过期」的规则，按同方法、同路径、同目标主机分组：完全重复、被更宽且优先级更高的规则遮蔽、
        条件不同但响应完全相同。只读，不改规则、不写调用日志。
      </p>

      <div class="duplicate-toolbar">
        <PtBadge v-if="payload" :tone="badge.tone" data-testid="duplicate-state">{{ badge.label }}</PtBadge>
        <span v-if="payload" class="duplicate-summary" data-testid="duplicate-summary">{{ summaryText }}</span>
        <el-button size="small" plain data-testid="duplicate-refresh" @click="load">重新检测</el-button>
      </div>

      <p v-if="error" class="duplicate-error" data-testid="duplicate-error">{{ error }}</p>

      <template v-if="payload">
        <div v-if="clean" class="duplicate-clean" data-testid="duplicate-clean">
          当前环境没有发现完全重复、被遮蔽或响应相同的规则。
        </div>

        <div v-else class="duplicate-groups" data-testid="duplicate-groups">
          <div
            v-for="group in groups"
            :key="`${group.method}-${group.path}-${group.targetHost || ''}`"
            class="duplicate-group"
            data-testid="duplicate-group"
            :data-path="group.path"
            :data-findings="duplicateGroupCount(group)"
          >
            <div class="duplicate-group-head">
              <b class="mono" data-testid="duplicate-group-title">{{ duplicateGroupTitle(group) }}</b>
              <span class="duplicate-muted">{{ group.ruleCount }} 条生效规则 · {{ duplicateGroupCount(group) }} 处问题</span>
            </div>

            <div
              v-for="(finding, index) in group.findings"
              :key="`${finding.type}-${finding.winner?.ruleId}-${finding.target?.ruleId}-${index}`"
              class="duplicate-finding"
              data-testid="duplicate-finding"
              :data-type="finding.type"
              :data-level="finding.level"
            >
              <div class="duplicate-finding-head">
                <PtBadge :tone="duplicateTypeMeta(finding.type).tone" data-testid="duplicate-finding-type">
                  {{ duplicateTypeMeta(finding.type).label }}
                </PtBadge>
                <span class="duplicate-level">{{ duplicateLevelLabel(finding.level) }}</span>
                <span class="duplicate-headline" data-testid="duplicate-finding-headline">
                  {{ duplicateFindingHeadline(finding) }}
                </span>
              </div>

              <div class="duplicate-pair">
                <div class="duplicate-rule" data-testid="duplicate-finding-winner">
                  <div class="duplicate-rule-title">
                    <b>先命中 / 更宽：{{ duplicateRuleLabel(finding.winner) }}</b>
                    <span class="duplicate-muted">优先级 {{ finding.winner?.priority ?? '-' }}</span>
                  </div>
                  <div class="duplicate-rule-line">{{ finding.winner?.conditionSummary }}</div>
                  <div class="duplicate-rule-line">响应：{{ finding.winner?.responseBrief }}</div>
                  <el-button
                    size="small"
                    text
                    type="primary"
                    data-testid="duplicate-open-winner"
                    @click="openRule(finding.winner)"
                  >
                    打开规则
                  </el-button>
                </div>
                <div class="duplicate-arrow">→</div>
                <div class="duplicate-rule" data-testid="duplicate-finding-target">
                  <div class="duplicate-rule-title">
                    <b>被遮蔽 / 副本：{{ duplicateRuleLabel(finding.target) }}</b>
                    <span class="duplicate-muted">优先级 {{ finding.target?.priority ?? '-' }}</span>
                  </div>
                  <div class="duplicate-rule-line">{{ finding.target?.conditionSummary }}</div>
                  <div class="duplicate-rule-line">响应：{{ finding.target?.responseBrief }}</div>
                  <el-button
                    size="small"
                    text
                    type="primary"
                    data-testid="duplicate-open-target"
                    @click="openRule(finding.target)"
                  >
                    打开规则
                  </el-button>
                </div>
              </div>

              <div class="duplicate-reason" data-testid="duplicate-finding-reason">{{ finding.reason }}</div>
              <div class="duplicate-suggestion" data-testid="duplicate-finding-suggestion">建议：{{ finding.suggestion }}</div>
            </div>
          </div>
        </div>
      </template>
    </div>
    <template #footer>
      <el-button @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.duplicate-tip {
  margin: 0 0 12px;
  color: var(--el-text-color-secondary);
  font-size: 13px;
  line-height: 1.6;
}

.duplicate-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.duplicate-summary {
  flex: 1 1 260px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.duplicate-error {
  margin: 0 0 12px;
  color: var(--el-color-danger);
  font-size: 13px;
}

.duplicate-clean {
  padding: 14px 12px;
  border-radius: 6px;
  background: var(--el-color-success-light-9);
  border: 1px solid var(--el-color-success-light-5);
  color: var(--el-text-color-regular);
  font-size: 13px;
}

.duplicate-groups {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.duplicate-group {
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 10px 12px;
}

.duplicate-group-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.duplicate-muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}

.duplicate-finding {
  border-top: 1px dashed var(--el-border-color-lighter);
  padding-top: 10px;
  margin-top: 10px;
}

.duplicate-finding:first-of-type {
  border-top: none;
  padding-top: 0;
  margin-top: 0;
}

.duplicate-finding-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.duplicate-level {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.duplicate-headline {
  font-size: 13px;
  font-weight: 600;
}

.duplicate-pair {
  display: flex;
  align-items: stretch;
  gap: 8px;
}

.duplicate-rule {
  flex: 1 1 0;
  min-width: 0;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  padding: 8px 10px;
  background: var(--el-fill-color-lighter);
}

.duplicate-arrow {
  display: flex;
  align-items: center;
  color: var(--el-text-color-secondary);
  font-size: 16px;
}

.duplicate-rule-title {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13px;
  margin-bottom: 4px;
}

.duplicate-rule-line {
  font-size: 12px;
  color: var(--el-text-color-regular);
  line-height: 1.6;
  word-break: break-word;
}

.duplicate-reason {
  margin-top: 8px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  line-height: 1.6;
}

.duplicate-suggestion {
  margin-top: 4px;
  font-size: 13px;
  color: var(--el-color-primary);
  line-height: 1.6;
}
</style>
