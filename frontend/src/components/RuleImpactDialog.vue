<script setup>
import { computed, ref, watch } from 'vue'
import { getHttpRuleImpact } from '../api/httpRules'
import {
  DEFAULT_IMPACT_WINDOW_HOURS,
  IMPACT_WINDOW_OPTIONS,
  competitorRows,
  impactNextActiveText,
  impactRiskMeta,
  impactRuleLine,
  impactTrafficText,
  recentHitRows,
  scenarioRows
} from '../utils/ruleImpact'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  rule: { type: Object, default: null },
  initialHours: { type: Number, default: DEFAULT_IMPACT_WINDOW_HOURS }
})
const emit = defineEmits(['update:modelValue'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const hours = ref(props.initialHours || DEFAULT_IMPACT_WINDOW_HOURS)
const loading = ref(false)
const error = ref('')
const impact = ref(null)

const risk = computed(() => impactRiskMeta(impact.value?.riskLevel, impact.value?.riskLabel))
const ruleLine = computed(() => impactRuleLine(impact.value))
const trafficText = computed(() => impactTrafficText(impact.value))
const nextText = computed(() => impactNextActiveText(impact.value))
const scenarios = computed(() => scenarioRows(impact.value))
const competitors = computed(() => competitorRows(impact.value))
const warnings = computed(() => (Array.isArray(impact.value?.warnings) ? impact.value.warnings : []))
const recent = computed(() => recentHitRows(impact.value))

watch(
  () => [props.modelValue, props.rule?.id],
  ([open]) => {
    if (!open) return
    hours.value = props.initialHours || DEFAULT_IMPACT_WINDOW_HOURS
    error.value = ''
    impact.value = null
    load()
  }
)

async function load() {
  const ruleId = props.rule?.id
  if (!props.projectId || !ruleId) {
    error.value = '缺少规则信息，无法查看影响范围'
    impact.value = null
    return
  }
  error.value = ''
  loading.value = true
  try {
    const { data } = await getHttpRuleImpact(props.projectId, ruleId, hours.value)
    impact.value = data
  } catch (err) {
    impact.value = null
    error.value = err?.response?.data?.message || err?.message || '影响范围加载失败'
  } finally {
    loading.value = false
  }
}

function changeWindow(value) {
  if (hours.value === value) return
  hours.value = value
  load()
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="影响范围"
    width="min(760px, 94vw)"
    top="7vh"
    class="impact-dialog"
    :close-on-click-modal="false"
  >
    <div class="impact-body" :data-testid="impact ? 'impact-result' : 'impact-empty'" v-loading="loading">
      <p v-if="error" class="impact-error" data-testid="impact-error">{{ error }}</p>

      <template v-if="impact">
        <div class="impact-head">
          <span class="impact-rule mono" data-testid="impact-rule">
            #{{ impact.ruleId }} {{ ruleLine.method }} {{ ruleLine.path }}
          </span>
          <PtBadge :tone="ruleLine.stateTone" data-testid="impact-state">{{ ruleLine.stateText }}</PtBadge>
          <span class="impact-muted">{{ ruleLine.environment }}</span>
          <PtBadge :tone="risk.tone" data-testid="impact-risk">{{ risk.label }}</PtBadge>
        </div>
        <p class="impact-rule-name" data-testid="impact-rule-name">
          {{ impact.ruleName || '未命名规则' }}
          <span v-if="ruleLine.expiresAt" class="impact-muted"> · 有效期至 {{ ruleLine.expiresAt }}</span>
        </p>
        <p class="impact-summary" data-testid="impact-summary">{{ impact.summary }}</p>

        <div class="impact-window">
          <span class="impact-muted">统计窗口</span>
          <el-radio-group
            :model-value="hours"
            size="small"
            data-testid="impact-window-group"
            @change="changeWindow"
          >
            <el-radio-button
              v-for="option in IMPACT_WINDOW_OPTIONS"
              :key="option.value"
              :value="option.value"
              :label="option.value"
              :data-testid="`impact-window-${option.value}`"
            >{{ option.label }}</el-radio-button>
          </el-radio-group>
        </div>

        <dl class="impact-grid">
          <div>
            <dt>近期流量</dt>
            <dd data-testid="impact-hits">{{ trafficText }}</dd>
          </div>
          <div>
            <dt>停用 / 删除后</dt>
            <dd data-testid="impact-next-active">{{ nextText }}</dd>
          </div>
        </dl>

        <p
          v-if="warnings.length"
          class="impact-warnings"
          data-testid="impact-warnings"
        >
          <span class="impact-warning-title">需要留意</span>
          <span
            v-for="(text, index) in warnings"
            :key="index"
            class="impact-warning-item"
            data-testid="impact-warning-item"
          >{{ text }}</span>
        </p>

        <div class="impact-section-title">场景引用（{{ scenarios.length }}）</div>
        <div v-if="scenarios.length" class="impact-list" data-testid="impact-scenarios">
          <div
            v-for="row in scenarios"
            :key="`scenario-${row.id}`"
            class="impact-row"
            data-testid="impact-scenario-item"
          >
            <span class="impact-name">{{ row.name }}</span>
            <PtBadge :tone="row.tone">{{ row.tag }}</PtBadge>
            <span v-if="row.description" class="impact-muted">{{ row.description }}</span>
          </div>
        </div>
        <p v-else class="impact-muted" data-testid="impact-scenarios-empty">
          同环境没有场景引用这条规则。
        </p>

        <div class="impact-section-title">同接口其他规则（按匹配次序，{{ competitors.length }}）</div>
        <div v-if="competitors.length" class="impact-list" data-testid="impact-competitors">
          <div
            v-for="row in competitors"
            :key="`competitor-${row.ruleId}`"
            class="impact-row"
            data-testid="impact-competitor-item"
          >
            <span class="mono impact-id">#{{ row.ruleId }}</span>
            <span class="impact-name">{{ row.ruleName }}</span>
            <span class="impact-muted">优先级 {{ row.priority }}</span>
            <PtBadge :tone="row.tone">{{ row.relation }}</PtBadge>
          </div>
        </div>
        <p v-else class="impact-muted" data-testid="impact-competitors-empty">
          同环境没有其他同 method/path/targetHost 的规则。
        </p>

        <div class="impact-section-title">最近命中（最多 3 条）</div>
        <div v-if="recent.length" class="impact-list" data-testid="impact-recent">
          <div
            v-for="row in recent"
            :key="`recent-${row.logId}`"
            class="impact-recent-row"
            data-testid="impact-recent-item"
          >
            <span class="impact-muted">{{ row.timeText }}</span>
            <span class="mono impact-request">{{ row.requestText }}</span>
            <span v-if="row.traceId" class="mono impact-muted" data-testid="impact-trace-id">
              {{ row.traceId }}
            </span>
            <span v-if="row.responseSummary" class="impact-muted">{{ row.responseSummary }}</span>
          </div>
        </div>
        <p v-else class="impact-muted" data-testid="impact-recent-empty">该窗口内没有命中记录。</p>

        <p class="impact-tip">
          影响范围来自场景引用、同接口规则优先级和已有调用日志的只读汇总，不会写入新日志或改动规则。
        </p>
      </template>
    </div>

    <template #footer>
      <el-button size="small" :loading="loading" data-testid="impact-refresh" @click="load">刷新</el-button>
      <el-button size="small" @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.impact-body {
  min-height: 120px;
}

.impact-error {
  margin: 0 0 8px;
  font-size: 12px;
  color: var(--pt-danger);
}

.impact-head {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.impact-rule {
  font-size: 12.5px;
  font-weight: 600;
}

.impact-rule-name {
  margin: 6px 0 0;
  font-size: 13px;
  font-weight: 600;
}

.impact-summary {
  margin: 8px 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
  font-size: 12px;
  line-height: 1.7;
}

.impact-window {
  display: flex;
  gap: 8px;
  align-items: center;
  margin-bottom: 10px;
}

.impact-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 8px 14px;
  margin: 0 0 10px;
  padding: 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.impact-grid dt {
  font-size: 11px;
  color: var(--pt-muted);
  margin-bottom: 2px;
}

.impact-grid dd {
  margin: 0;
  font-size: 12px;
  overflow-wrap: anywhere;
}

.impact-warnings {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 0 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-warning);
  border-radius: var(--pt-r-sm);
  font-size: 12px;
  line-height: 1.6;
}

.impact-warning-title {
  font-size: 11px;
  font-weight: 600;
  color: var(--pt-warning);
}

.impact-section-title {
  margin: 10px 0 6px;
  font-size: 12px;
  font-weight: 600;
}

.impact-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 180px;
  overflow: auto;
  padding: 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.impact-row,
.impact-recent-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  font-size: 12px;
}

.impact-name {
  font-weight: 600;
}

.impact-id {
  color: var(--pt-muted);
}

.impact-request {
  overflow-wrap: anywhere;
}

.impact-muted {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.impact-tip {
  margin: 10px 0 0;
  font-size: 11.5px;
  color: var(--pt-muted);
  line-height: 1.6;
}
</style>
