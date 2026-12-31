<script setup>
import { computed, ref, watch } from 'vue'
import { getExpiryReminders } from '../api/httpRules'
import {
  EXPIRY_WINDOW_OPTIONS,
  expiryRemainingText,
  expiryStateMeta,
  reminderOwnerGroups,
  reminderOwnerText,
  reminderSummaryText
} from '../utils/ruleOwnership'
import { formatDateTime } from '../utils/time'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  visible: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environmentCode: { type: String, default: '' }
})
const emit = defineEmits(['update:visible', 'open-rule'])

const days = ref(7)
const loading = ref(false)
const error = ref('')
const payload = ref(null)

const items = computed(() => (Array.isArray(payload.value?.items) ? payload.value.items : []))
const groups = computed(() => reminderOwnerGroups(payload.value))
const summaryText = computed(() => reminderSummaryText(payload.value?.summary))

watch(
  () => props.visible,
  (open) => {
    if (!open) return
    days.value = 7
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
    const { data } = await getExpiryReminders(props.projectId, props.environmentCode, days.value)
    payload.value = data
  } catch (err) {
    payload.value = null
    error.value = err?.response?.data?.message || err?.message || '到期提醒加载失败'
  } finally {
    loading.value = false
  }
}

function changeWindow(value) {
  if (days.value === value) return
  days.value = value
  load()
}

function close() {
  emit('update:visible', false)
}

function openRule(item) {
  emit('open-rule', item.ruleId)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="到期提醒"
    width="min(760px, 94vw)"
    top="7vh"
    class="expiry-dialog"
    :close-on-click-modal="false"
    @update:model-value="(value) => emit('update:visible', value)"
  >
    <div class="expiry-body" v-loading="loading">
      <p class="expiry-tip">
        列出当前环境近 N 天内已过期、以及启用中且即将过期的规则；责任人按「规则责任人 → 环境责任人 →
        项目负责人」回退，只读，不会改动规则或写日志。
      </p>

      <div class="expiry-toolbar">
        <span class="expiry-muted">提醒窗口</span>
        <el-radio-group
          :model-value="days"
          size="small"
          data-testid="expiry-window-group"
          @change="changeWindow"
        >
          <el-radio-button
            v-for="option in EXPIRY_WINDOW_OPTIONS"
            :key="option.value"
            :value="option.value"
            :label="option.value"
            :data-testid="`expiry-window-${option.value}`"
          >{{ option.label }}</el-radio-button>
        </el-radio-group>
      </div>

      <p v-if="error" class="expiry-error" data-testid="expiry-error">{{ error }}</p>

      <template v-if="payload">
        <p class="expiry-summary" data-testid="expiry-summary">
          <span>环境 {{ payload.environment }} · 窗口 {{ payload.windowDays }} 天</span>
          <span>{{ summaryText }}</span>
        </p>

        <template v-if="items.length">
          <div class="expiry-section-title">按责任人分组</div>
          <div class="expiry-groups" data-testid="expiry-owner-groups">
            <div
              v-for="group in groups"
              :key="`owner-${group.owner}`"
              class="expiry-group"
              data-testid="expiry-owner-group"
            >
              <span class="expiry-group-name">{{ group.displayName }}</span>
              <span class="expiry-muted">{{ group.sourceLabel }}</span>
              <span class="expiry-group-count">{{ group.total }} 条</span>
            </div>
          </div>

          <div class="expiry-section-title">待处理规则（按到期时间升序，{{ items.length }} 条）</div>
          <div class="expiry-list" data-testid="expiry-items">
            <div
              v-for="item in items"
              :key="`item-${item.ruleId}`"
              class="expiry-row"
              :data-rule-id="item.ruleId"
              data-testid="expiry-item"
            >
              <div class="expiry-row-main">
                <span class="mono expiry-id">#{{ item.ruleId }}</span>
                <span class="expiry-name">{{ item.ruleName || '未命名规则' }}</span>
                <span class="mono expiry-request">{{ item.method }} {{ item.path }}</span>
                <PtBadge :tone="expiryStateMeta(item.state).tone" data-testid="expiry-item-state">
                  {{ expiryStateMeta(item.state).label }}
                </PtBadge>
                <span class="expiry-remaining" data-testid="expiry-item-remaining">
                  {{ expiryRemainingText(item) }}
                </span>
              </div>
              <div class="expiry-row-meta">
                <span class="expiry-muted">到期 {{ formatDateTime(item.expiresAt) }}</span>
                <span class="expiry-muted" data-testid="expiry-item-owner">{{ reminderOwnerText(item) }}</span>
                <el-button
                  size="small"
                  link
                  type="primary"
                  data-testid="expiry-open-rule"
                  @click="openRule(item)"
                >打开规则</el-button>
              </div>
            </div>
          </div>
        </template>
        <p v-else class="expiry-empty" data-testid="expiry-empty">
          当前环境在 {{ payload.windowDays }} 天内没有已过期或即将过期的规则。
        </p>
      </template>
    </div>

    <template #footer>
      <el-button size="small" :loading="loading" data-testid="expiry-refresh" @click="load">刷新</el-button>
      <el-button size="small" @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.expiry-body {
  min-height: 120px;
}

.expiry-tip {
  margin: 0 0 10px;
  font-size: 11.5px;
  color: var(--pt-muted);
  line-height: 1.6;
}

.expiry-toolbar {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 10px;
}

.expiry-error {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--pt-danger);
}

.expiry-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin: 0 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
  font-size: 12px;
}

.expiry-section-title {
  margin: 10px 0 6px;
  font-size: 12px;
  font-weight: 600;
}

.expiry-groups {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.expiry-group {
  display: inline-flex;
  gap: 6px;
  align-items: center;
  padding: 5px 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
  font-size: 12px;
}

.expiry-group-name {
  font-weight: 600;
}

.expiry-group-count {
  color: var(--pt-muted);
}

.expiry-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 320px;
  overflow: auto;
  padding: 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.expiry-row {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 6px 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: #fff;
  font-size: 12px;
}

.expiry-row-main,
.expiry-row-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.expiry-id {
  color: var(--pt-muted);
}

.expiry-name {
  font-weight: 600;
}

.expiry-request {
  overflow-wrap: anywhere;
}

.expiry-remaining {
  margin-left: auto;
  font-weight: 600;
}

.expiry-muted {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.expiry-empty {
  margin: 12px 0 0;
  font-size: 12px;
  color: var(--pt-muted);
}
</style>
