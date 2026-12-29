<script setup>
/**
 * 「时间趋势」弹窗：一环境一次读，按所选档位（近 1 小时 / 6 小时 / 24 小时 / 7 天 / 30 天）画出
 * 命中 / 未命中 / 故障注入的分桶柱。所有归一化都在 `utils/hitTrend.js` 里做过测试，这里只负责画和
 * 把下钻条件原样交给父级（父级知道日志页的路由 scope），弹窗自己永远不编造数字：读失败就明说读失败。
 */
import { computed, ref, watch } from 'vue'
import { getHitTrend } from '../api/httpRules'
import {
  GRANULARITY_LABELS, TREND_WINDOWS, bucketTooltip, barHeight, normalizeTrend,
  trendTotalsText, trendWindow
} from '../utils/hitTrend'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environment: { type: String, default: '' },
  title: { type: String, default: '时间趋势' },
  ruleIds: { type: Array, default: () => [] },
  paths: { type: Array, default: () => [] }
})
const emit = defineEmits(['update:modelValue', 'open-logs'])

const windowKey = ref('24h')
const data = ref(null)
const loading = ref(false)
const loadError = ref('')

const activeWindow = computed(() => trendWindow(windowKey.value))
const trend = computed(() => normalizeTrend(data.value))
const totalsText = computed(() => trendTotalsText(trend.value, activeWindow.value.label))
const hasFaults = computed(() => trend.value.totals.faults > 0)
const hasMisses = computed(() => trend.value.totals.misses > 0)
const singleRuleId = computed(() => props.ruleIds.length === 1 ? props.ruleIds[0] : undefined)
const singlePath = computed(() => props.paths.length === 1 ? props.paths[0] : undefined)

watch(() => props.modelValue, (visible) => {
  if (visible) load()
})
watch(windowKey, () => {
  if (props.modelValue) load()
})

async function load() {
  if (!props.projectId || !props.environment) return
  loading.value = true
  loadError.value = ''
  try {
    const { data: payload } = await getHitTrend(props.projectId, props.environment, {
      granularity: activeWindow.value.granularity,
      hours: activeWindow.value.hours,
      ruleIds: props.ruleIds,
      paths: props.paths
    })
    data.value = payload
  } catch (error) {
    data.value = null
    loadError.value = error.response?.data?.message || error.message || '趋势读取失败'
  } finally {
    loading.value = false
  }
}

/** 下钻：把和这张图同一批条件的筛选交给日志页（地址栏可分享、可回退）。 */
function drill(extra = {}) {
  emit('open-logs', {
    ruleId: singleRuleId.value,
    path: singlePath.value,
    trendTitle: props.title,
    ...extra
  })
}
</script>

<template>
  <el-dialog
    :model-value="modelValue"
    :title="`${title} · ${activeWindow.label}命中趋势`"
    width="720px"
    top="8vh"
    append-to-body
    class="ht-dialog"
    data-testid="ht-dialog"
    @update:model-value="emit('update:modelValue', $event)"
  >
    <div class="ht-toolbar">
      <el-radio-group v-model="windowKey" size="small" data-testid="ht-granularity">
        <el-radio-button v-for="win in TREND_WINDOWS" :key="win.key" :value="win.key">
          {{ win.label }}
        </el-radio-button>
      </el-radio-group>
      <span class="ht-totals" data-testid="ht-totals">{{ totalsText }}</span>
    </div>

    <p v-if="loading" class="ht-state">正在按日志分桶…</p>
    <p v-else-if="loadError" class="ht-state ht-error">{{ loadError }}，可关闭后重试。</p>
    <p v-else-if="trend.empty" class="ht-state">
      这个窗口还没有调用记录。有人请求过这个接口后，柱子会自动出现。
    </p>

    <div v-else class="ht-chart" data-testid="ht-chart">
      <div class="ht-bars">
        <div v-for="bar in trend.bars" :key="bar.t" class="ht-col" :title="bucketTooltip(bar)">
          <div class="ht-stack">
            <div class="ht-bar ht-hits" :style="{ height: `${barHeight(bar.hits, trend.peak)}%` }">
              <div v-if="bar.faults" class="ht-bar ht-faults"
                :style="{ height: `${bar.faults >= bar.hits ? 100 : Math.round(bar.faults / bar.hits * 100)}%` }" />
            </div>
            <div class="ht-bar ht-misses" :style="{ height: `${barHeight(bar.misses, trend.peak)}%` }" />
          </div>
        </div>
      </div>
      <div class="ht-axis">
        <span v-for="(bar, i) in trend.bars" :key="bar.t"
          :class="{ 'is-tick': i === 0 || i === trend.bars.length - 1
            || i === Math.floor(trend.bars.length / 4) || i === Math.floor(trend.bars.length / 2)
            || i === Math.floor((trend.bars.length * 3) / 4) }">{{ i === 0 || i === trend.bars.length - 1
          || [Math.floor(trend.bars.length / 4), Math.floor(trend.bars.length / 2),
            Math.floor((trend.bars.length * 3) / 4)].includes(i) ? bar.label : '·' }}</span>
      </div>
      <div class="ht-legend">
        <span><i class="ht-key ht-key-hits" />命中（含下方橙色故障段）</span>
        <span><i class="ht-key ht-key-misses" />没命中</span>
        <span><i class="ht-key ht-key-faults" />被故障注入（超时/断连）</span>
      </div>
    </div>

    <p v-if="!loading && !loadError && !trend.empty" class="ht-note">
      柱子按{{ GRANULARITY_LABELS[trend.granularity] }}整点{{ trend.granularity === 'day' ? '（UTC 自然日）' : '' }}对齐；
      橙色段是命中里被故障注入拦截的部分，所以它包含在绿色高度里，不是额外的请求。
    </p>

    <template #footer>
      <div class="ht-foot">
        <el-button size="small" text @click="emit('update:modelValue', false)">关闭</el-button>
        <span class="ht-foot-actions">
          <el-button size="small" data-testid="ht-drill-all" @click="drill()">看全部调用日志</el-button>
          <el-button v-if="hasMisses" size="small" data-testid="ht-drill-miss" @click="drill({ matched: false })">只看没命中的</el-button>
          <el-button v-if="hasFaults" size="small" type="danger" plain data-testid="ht-drill-fault"
            @click="drill({ fault: true })">只看故障注入</el-button>
        </span>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.ht-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: var(--pt-space-3);
  flex-wrap: wrap;
  margin-bottom: var(--pt-space-3);
}

.ht-totals {
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
}

.ht-state {
  margin: var(--pt-space-4) 0;
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  text-align: center;
}

.ht-error {
  color: var(--pt-danger);
}

.ht-bars {
  display: flex;
  align-items: flex-end;
  gap: 2px;
  height: 180px;
  padding: 0 2px;
  border-bottom: 1px solid var(--pt-border);
}

.ht-col {
  flex: 1;
  display: flex;
  align-items: flex-end;
  min-width: 0;
  height: 100%;
}

.ht-stack {
  display: flex;
  align-items: flex-end;
  gap: 1px;
  width: 100%;
  height: 100%;
}

.ht-bar {
  flex: 1;
  min-width: 2px;
  border-radius: 2px 2px 0 0;
  position: relative;
}

.ht-hits {
  background: var(--pt-ok);
}

.ht-misses {
  background: var(--pt-danger);
  opacity: 0.75;
}

.ht-faults {
  position: absolute;
  left: 0;
  right: 0;
  bottom: 0;
  flex: none;
  background: var(--pt-warn);
  border-radius: 0 0 2px 2px;
}

.ht-axis {
  display: flex;
  gap: 2px;
  margin-top: 4px;
}

.ht-axis span {
  flex: 1;
  text-align: center;
  font-size: 10px;
  color: var(--pt-text-disabled);
  white-space: nowrap;
  overflow: hidden;
}

.ht-axis span.is-tick {
  color: var(--pt-muted);
}

.ht-legend {
  display: flex;
  gap: var(--pt-space-4);
  margin-top: var(--pt-space-2);
  font-size: var(--pt-font-xs);
  color: var(--pt-muted);
}

.ht-legend span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.ht-key {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 2px;
}

.ht-key-hits {
  background: var(--pt-ok);
}

.ht-key-misses {
  background: var(--pt-danger);
  opacity: 0.75;
}

.ht-key-faults {
  background: var(--pt-warn);
}

.ht-note {
  margin: var(--pt-space-3) 0 0;
  color: var(--pt-text-disabled);
  font-size: var(--pt-font-xs);
}

.ht-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
</style>
