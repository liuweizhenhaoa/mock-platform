<script setup>
import { ref, watch } from 'vue'
import { ElMessage } from '../element'
import { getHttpRuleDiagnostics } from '../api/httpRules'
import { formatDateTime } from '../utils/time'

const props = defineProps({
  visible: { type: Boolean, default: false },
  projectId: { type: [Number, String], default: null },
  environmentCode: { type: String, default: '' }
})
const emit = defineEmits(['update:visible', 'open-rule'])

const loading = ref(false)
const report = ref(null)

const kindLabels = {
  EXPIRED: '已过期',
  EXPIRING_SOON: '即将过期',
  DISABLED: '已禁用',
  DUPLICATE: '重复规则',
  NEVER_HIT: '从未命中',
  UNUSED: '长期未命中'
}
const severityTypes = { error: 'danger', warning: 'warning', info: 'info' }
const severityLabels = { error: '错误', warning: '注意', info: '提示' }

const summaryItems = [
  { key: 'rules', label: '规则总数' },
  { key: 'active', label: '生效中' },
  { key: 'expired', label: '已过期', tone: 'danger' },
  { key: 'expiringSoon', label: '24h 内过期', tone: 'warning' },
  { key: 'duplicateGroups', label: '重复组', tone: 'warning' },
  { key: 'neverHit', label: '从未命中' },
  { key: 'unused', label: '30 天未命中' }
]

watch(
  () => props.visible,
  (visible) => {
    if (visible) load()
  }
)

async function load() {
  if (!props.projectId || !props.environmentCode) return
  loading.value = true
  try {
    const { data } = await getHttpRuleDiagnostics(props.projectId, props.environmentCode)
    report.value = data
  } catch (error) {
    ElMessage.error(error.response?.data?.message || '规则体检失败')
  } finally {
    loading.value = false
  }
}

function close() {
  emit('update:visible', false)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="规则体检"
    width="920px"
    append-to-body
    @update:model-value="emit('update:visible', $event)"
  >
    <p class="diagnostics-lead">
      只读检查当前环境 {{ environmentCode }} 的规则，不会修改任何数据。过期、重复和长期未命中的规则最有可能是配置遗漏。
    </p>

    <div v-if="report" class="summary-grid">
      <div
        v-for="item in summaryItems"
        :key="item.key"
        class="summary-card"
        :class="item.tone ? `is-${item.tone}` : ''"
      >
        <span class="summary-value">{{ report.summary?.[item.key] ?? 0 }}</span>
        <span class="summary-label">{{ item.label }}</span>
      </div>
    </div>

    <el-table
      v-loading="loading"
      :data="report?.issues || []"
      border
      size="small"
      max-height="430"
      empty-text="没有发现问题，规则状态良好"
    >
      <el-table-column label="级别" width="76">
        <template #default="{ row }">
          <el-tag :type="severityTypes[row.severity] || 'info'" size="small" disable-transitions>
            {{ severityLabels[row.severity] || '提示' }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column label="类型" width="104">
        <template #default="{ row }">{{ kindLabels[row.kind] || row.kind }}</template>
      </el-table-column>
      <el-table-column label="规则" min-width="250">
        <template #default="{ row }">
          <button type="button" class="rule-link" @click="emit('open-rule', row.ruleId)">
            <span class="mono rule-target">{{ row.method }} {{ row.path }}</span>
            <small>{{ row.ruleName }}</small>
          </button>
        </template>
      </el-table-column>
      <el-table-column label="说明" min-width="280">
        <template #default="{ row }">
          <span>{{ row.message }}</span>
          <small v-if="row.relatedRuleIds?.length" class="related-note">
            关联规则 #{{ row.relatedRuleIds.join('、#') }}
          </small>
        </template>
      </el-table-column>
      <el-table-column label="最近命中" width="160">
        <template #default="{ row }">
          <span class="mono muted">{{ row.lastHitAt ? formatDateTime(row.lastHitAt) : '从未命中' }}</span>
        </template>
      </el-table-column>
    </el-table>

    <p v-if="report" class="diagnostics-foot">
      生成于 {{ formatDateTime(report.generatedAt) }} · 共 {{ report.summary?.issues ?? 0 }} 条提示
    </p>

    <template #footer>
      <el-button :loading="loading" @click="load">重新检查</el-button>
      <el-button type="primary" @click="close">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.diagnostics-lead {
  margin: 0 0 var(--pt-space-3);
  color: var(--pt-muted);
  font-size: var(--pt-font-sm);
  line-height: var(--pt-lh-sm);
}

.summary-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(96px, 1fr));
  gap: var(--pt-space-2);
  margin-bottom: var(--pt-space-3);
}

.summary-card {
  display: flex;
  flex-direction: column;
  gap: 2px;
  padding: var(--pt-space-2) var(--pt-space-3);
  border: 1px solid var(--pt-line-soft);
  border-radius: var(--pt-r-md);
  background: var(--pt-panel-2);
}

.summary-value {
  font-size: 20px;
  font-weight: 650;
  line-height: 1.1;
  color: var(--pt-text);
}

.summary-label {
  color: var(--pt-muted);
  font-size: var(--pt-font-xs);
}

.summary-card.is-danger .summary-value {
  color: var(--pt-danger);
}

.summary-card.is-warning .summary-value {
  color: var(--pt-warning, #b7791f);
}

.rule-link {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding: 0;
  border: 0;
  background: none;
  text-align: left;
  cursor: pointer;
  color: var(--pt-text);
}

.rule-link:hover .rule-target {
  color: var(--pt-primary, #2563eb);
  text-decoration: underline;
}

.rule-target {
  font-size: var(--pt-font-sm);
  overflow-wrap: anywhere;
}

.rule-link small,
.related-note {
  display: block;
  margin-top: 1px;
  color: var(--pt-faint);
  font-size: 10.5px;
}

.diagnostics-foot {
  margin: var(--pt-space-2) 0 0;
  color: var(--pt-faint);
  font-size: var(--pt-font-xs);
}
</style>
