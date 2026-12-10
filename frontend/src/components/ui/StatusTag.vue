<script setup>
import { computed } from 'vue'

const props = defineProps({
  status: { type: String, default: 'neutral' },
  label: { type: String, default: '' },
  // kept for API compatibility; the prototype status language is dot + text
  effect: { type: String, default: 'light' }
})

const STATUS_MAP = {
  success: { tone: 'ok', label: '成功' },
  warning: { tone: 'warn', label: '警告' },
  danger: { tone: 'danger', label: '异常' },
  error: { tone: 'danger', label: '异常' },
  info: { tone: 'info', label: '信息' },
  neutral: { tone: 'neutral', label: '-' },
  online: { tone: 'ok', label: '在线' },
  offline: { tone: 'danger', label: '离线' },
  enabled: { tone: 'ok', label: '启用' },
  disabled: { tone: 'neutral', label: '停用' },
  valid: { tone: 'ok', label: '有效' },
  revoked: { tone: 'danger', label: '已吊销' },
  pending: { tone: 'warn', label: '待处理' },
  invalid: { tone: 'danger', label: '失败' }
}

const meta = computed(() => STATUS_MAP[props.status] || { tone: 'neutral', label: props.status })
</script>

<template>
  <span class="pt-status ui-status-tag" :class="`is-${meta.tone}`">
    <span class="pt-dot" aria-hidden="true" />
    <span>{{ label || meta.label }}</span>
  </span>
</template>

<style scoped>
.ui-status-tag {
  white-space: nowrap;
}
</style>
