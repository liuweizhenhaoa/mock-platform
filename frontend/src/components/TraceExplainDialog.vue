<script setup>
import { computed, ref, watch } from 'vue'
import { fetchRequestTrace } from '../api/logs'
import { missReasonText } from '../utils/missReason'
import {
  candidateRows,
  nearestRows,
  normalizeTraceId,
  outcomeMeta,
  traceFallbackText,
  traceHeadline
} from '../utils/requestTrace'
import PtBadge from './ui/PtBadge.vue'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: Number, default: null },
  initialTraceId: { type: String, default: '' }
})
const emit = defineEmits(['update:modelValue'])

const visible = computed({
  get: () => props.modelValue,
  set: (value) => emit('update:modelValue', value)
})

const traceInput = ref('')
const loading = ref(false)
const error = ref('')
const trace = ref(null)

const outcome = computed(() => outcomeMeta(trace.value?.outcome))
const nearest = computed(() => nearestRows(trace.value))
const candidates = computed(() => candidateRows(trace.value?.candidates))
const headline = computed(() => traceHeadline(trace.value))
const fallbackText = computed(() => traceFallbackText(trace.value))
const reasonLabel = computed(() =>
  trace.value?.missReasonLabel || missReasonText(trace.value?.missReason))

watch(
  () => props.modelValue,
  (open) => {
    if (!open) return
    trace.value = null
    error.value = ''
    loading.value = false
    traceInput.value = props.initialTraceId || ''
    if (traceInput.value.trim()) lookup()
  }
)

async function lookup() {
  const normalized = normalizeTraceId(traceInput.value)
  if (normalized.error) {
    error.value = normalized.error
    trace.value = null
    return
  }
  if (!props.projectId) {
    error.value = '缺少项目信息，无法查询追踪号'
    return
  }
  error.value = ''
  loading.value = true
  try {
    const { data } = await fetchRequestTrace(props.projectId, normalized.traceId)
    trace.value = data
  } catch (err) {
    trace.value = null
    error.value = err?.response?.data?.message || err?.message || '追踪查询失败'
  } finally {
    loading.value = false
  }
}
</script>

<template>
  <el-dialog
    v-model="visible"
    title="请求追踪解释"
    width="min(760px, 94vw)"
    top="7vh"
    class="trace-dialog"
    :close-on-click-modal="false"
  >
    <div class="trace-search">
      <el-input
        v-model="traceInput"
        size="small"
        clearable
        class="trace-input"
        placeholder="输入追踪号（响应头 X-Mock-Trace-Id 或调用方 X-Trace-Id）"
        @keyup.enter="lookup"
      />
      <el-button
        size="small"
        type="primary"
        :loading="loading"
        class="trace-lookup-btn"
        data-testid="trace-lookup-btn"
        @click="lookup"
      >追踪</el-button>
    </div>
    <p class="trace-tip">
      追踪号来自响应头 <code>X-Mock-Trace-Id</code>，或调用方自己在请求里带的 <code>X-Trace-Id</code>；
      查询只读，不会重放请求或写入新日志。
    </p>

    <p v-if="error" class="trace-error" data-testid="trace-error">{{ error }}</p>

    <div v-if="trace" class="trace-result" data-testid="trace-result">
      <div class="trace-head">
        <PtBadge :tone="outcome.tone" data-testid="trace-outcome">{{ outcome.label }}</PtBadge>
        <span class="trace-title" data-testid="trace-title">{{ headline }}</span>
        <span class="trace-muted mono">{{ trace.traceId || trace.requestedTraceId }}</span>
      </div>
      <p v-if="trace.explanation?.detail" class="trace-detail" data-testid="trace-detail">
        {{ trace.explanation.detail }}
      </p>

      <dl class="trace-grid">
        <div>
          <dt>请求</dt>
          <dd class="mono">{{ trace.method || '-' }} {{ trace.path || '-' }}
            <template v-if="trace.query">?{{ trace.query }}</template>
          </dd>
        </div>
        <div>
          <dt>环境</dt>
          <dd>{{ trace.environment || '-' }}</dd>
        </div>
        <div>
          <dt>调用日志</dt>
          <dd>#{{ trace.logId }} · {{ trace.type || '-' }} · {{ trace.durationMs ?? 0 }} ms</dd>
        </div>
        <div v-if="!trace.matched">
          <dt>未命中原因</dt>
          <dd>
            <span class="mono">{{ trace.missReason || 'UNKNOWN' }}</span>
            <span v-if="reasonLabel" class="trace-muted"> · {{ reasonLabel }}</span>
          </dd>
        </div>
        <div v-else>
          <dt>命中规则</dt>
          <dd>#{{ trace.ruleId }}「{{ trace.ruleName || '-' }}」
            <span v-if="trace.ruleOwner" class="trace-muted"> · 责任人 {{ trace.ruleOwner }}</span>
          </dd>
        </div>
        <div v-if="trace.scenario?.name">
          <dt>生效场景</dt>
          <dd>{{ trace.scenario.name }}<span v-if="trace.scenario.injectedCase" class="trace-muted">
            · 注入 Case {{ trace.scenario.injectedCase }}</span></dd>
        </div>
      </dl>

      <p v-if="fallbackText" class="trace-fallback" data-testid="trace-fallback">{{ fallbackText }}</p>

      <template v-if="!trace.matched && nearest.length">
        <div class="trace-section-title">最接近的候选（按失败条件数升序）</div>
        <div class="trace-list">
          <div v-for="row in nearest" :key="`nearest-${row.ruleId}`" class="trace-row">
            <span class="mono trace-rule">{{ row.label }}</span>
            <PtBadge tone="warn">差 {{ row.failedCount }} 个条件</PtBadge>
            <span class="trace-muted">{{ row.firstFailure || '条件全部满足但未被选中' }}</span>
          </div>
        </div>
      </template>

      <template v-if="candidates.length">
        <div class="trace-section-title">全部候选（{{ trace.candidatesTotal || candidates.length }} 条规则）</div>
        <div class="trace-list">
          <div v-for="row in candidates" :key="`cand-${row.ruleId}`" class="trace-candidate"
            :class="{ 'is-matched': row.matched }">
            <div class="trace-candidate-head">
              <span class="mono trace-rule">{{ row.label }}</span>
              <PtBadge :tone="row.matched ? 'ok' : 'neutral'">{{ row.matched ? '命中' : '未命中' }}</PtBadge>
              <span v-if="row.shadowedBy" class="trace-muted">被 #{{ row.shadowedBy }}
                {{ row.shadowedByName }} 遮蔽</span>
            </div>
            <div v-if="row.failures.length" class="trace-failures">
              <div v-for="(failure, index) in row.failures" :key="index" class="trace-failure">
                <span class="trace-failure-type">{{ failure.typeLabel }}</span>
                <span v-if="failure.key" class="mono">{{ failure.key }}</span>
                <span>{{ failure.message }}</span>
                <span v-if="failure.expected || failure.actual" class="trace-muted">
                  期望 {{ failure.expected || '-' }} / 实际 {{ failure.actual || '-' }}
                </span>
              </div>
            </div>
            <div v-else-if="row.matched" class="trace-muted">条件全部满足，本条规则应答。</div>
          </div>
        </div>
      </template>
      <p v-else-if="!trace.matched" class="trace-muted">没有可作为候选的规则（当前环境可能没有任何生效规则）。</p>
    </div>

    <template #footer>
      <el-button size="small" @click="visible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.trace-search {
  display: flex;
  gap: 8px;
  align-items: center;
}

.trace-input {
  flex: 1;
}

.trace-tip {
  margin: 8px 0 0;
  font-size: 11.5px;
  color: var(--pt-muted);
  line-height: 1.6;
}

.trace-error {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--pt-danger);
}

.trace-result {
  margin-top: 12px;
}

.trace-head {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.trace-title {
  font-size: 13px;
  font-weight: 600;
}

.trace-detail {
  margin: 6px 0 10px;
  font-size: 12px;
  line-height: 1.7;
}

.trace-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(220px, 1fr));
  gap: 8px 14px;
  margin: 0 0 10px;
  padding: 10px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.trace-grid dt {
  font-size: 11px;
  color: var(--pt-muted);
  margin-bottom: 2px;
}

.trace-grid dd {
  margin: 0;
  font-size: 12px;
  overflow-wrap: anywhere;
}

.trace-muted {
  font-size: 11.5px;
  color: var(--pt-muted);
}

.trace-fallback {
  margin: 0 0 10px;
  padding: 8px 10px;
  border: 1px solid var(--pt-warning);
  border-radius: var(--pt-r-sm);
  font-size: 12px;
  color: var(--pt-warning);
}

.trace-section-title {
  margin: 10px 0 6px;
  font-size: 12px;
  font-weight: 600;
}

.trace-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  max-height: 260px;
  overflow: auto;
  padding: 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  background: var(--pt-surface-2);
}

.trace-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  font-size: 12px;
}

.trace-rule {
  font-weight: 600;
  overflow-wrap: anywhere;
}

.trace-candidate {
  padding: 6px 8px;
  border: 1px solid var(--pt-line);
  border-radius: var(--pt-r-sm);
  font-size: 12px;
}

.trace-candidate.is-matched {
  border-color: var(--pt-ok, var(--pt-success));
}

.trace-candidate-head {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.trace-failures {
  margin-top: 4px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.trace-failure {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 11.5px;
  line-height: 1.6;
}

.trace-failure-type {
  font-weight: 600;
}
</style>
